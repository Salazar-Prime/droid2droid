package io.github.salazarprime.droid2droid;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds phones on this Wi-Fi that have Wireless debugging on. A phone always
 * advertises its connect service and, only while its pairing-code dialog is open, a
 * pairing service; both are named after the phone's ADB identity.
 *
 * <p>One phone can be advertised more than once. Each time Wireless debugging restarts
 * it picks a new port, and if the old advertisement has not expired yet the new one is
 * renamed "identity (2)". Advertisements say nothing about which is still alive, so
 * callers get every candidate and find out by connecting.
 */
final class Discovery {
    static final String CONNECT = "_adb-tls-connect._tcp";
    static final String PAIRING = "_adb-tls-pairing._tcp";

    private static final Pattern RENAMED = Pattern.compile("^(.+) \\(\\d+\\)$");

    static final class Service {
        final String type;
        /** The advertised name, unique among advertisements. */
        final String instance;
        /** The phone's identity: the advertised name without any "(2)" a rename added. */
        final String name;
        final String host;
        final int port;

        Service(String type, String instance, String host, int port) {
            this.type = type;
            this.instance = instance;
            this.name = identity(instance);
            this.host = host;
            this.port = port;
        }

        boolean isAt(String otherHost, int otherPort) {
            return port == otherPort && host.equals(otherHost);
        }
    }

    interface Listener {
        /** Called on the main thread whenever the set of resolved services changes. */
        void onServicesChanged();
    }

    private final NsdManager nsd;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Service> services = new ArrayList<>();
    private final ArrayDeque<Object[]> toResolve = new ArrayDeque<>();
    private final List<NsdManager.DiscoveryListener> active = new ArrayList<>();
    private Set<String> ownAddresses = Collections.emptySet();
    private boolean resolving;
    private boolean started;

    Discovery(Context context, Listener listener) {
        this.nsd = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        this.listener = listener;
    }

    static String identity(String instance) {
        Matcher renamed = RENAMED.matcher(instance);
        return renamed.matches() ? renamed.group(1) : instance;
    }

    /**
     * A search for one phone that a background thread can wait on: {@link #next} hands
     * out each place the phone is advertised, once, as it is discovered.
     */
    static final class Search implements Closeable {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final LinkedBlockingQueue<Service> found = new LinkedBlockingQueue<>();
        private final Set<String> offered = new HashSet<>();
        private Discovery discovery;
        private boolean closed;

        Search(Context context, String name) {
            main.post(() -> {
                if (closed) return;
                discovery = new Discovery(context, () -> {
                    for (Service service : discovery.candidates(CONNECT, name)) {
                        if (offered.add(service.host + ":" + service.port)) found.add(service);
                    }
                });
                discovery.start();
            });
        }

        /** The next place to try, or null when none turned up within the timeout. */
        Service next(long timeoutMs) throws InterruptedException {
            return found.poll(Math.max(0, timeoutMs), TimeUnit.MILLISECONDS);
        }

        @Override public void close() {
            main.post(() -> {
                closed = true;
                if (discovery != null) discovery.stop();
            });
        }
    }

    /** An open connection and the advertisement that led to it. */
    static final class Reached {
        final AdbConnection adb;
        final Service at;

        Reached(AdbConnection adb, Service at) {
            this.adb = adb;
            this.at = at;
        }
    }

    /**
     * Connects to the phone with this identity wherever it is advertised, trying each
     * place as it is discovered. Returns null if nothing answered within the search
     * time. For background threads; {@code skipHost} and {@code skipPort} name an
     * address already known not to answer.
     */
    static Reached reach(Context context, String name, String skipHost, int skipPort, AdbKey key,
            String keyName, int connectTimeoutMs, long searchMs, AdbConnection.ApprovalListener approval)
            throws AdbConnection.NotAuthorizedException, InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + searchMs;
        AdbConnection.NotAuthorizedException refused = null;
        try (Search search = new Search(context, name)) {
            while (true) {
                Service place = search.next(deadline - SystemClock.elapsedRealtime());
                if (place == null) break;
                if (skipHost != null && place.isAt(skipHost, skipPort)) continue;
                try {
                    return new Reached(AdbConnection.connect(place.host, place.port, key, keyName,
                            connectTimeoutMs, approval), place);
                } catch (AdbConnection.NotAuthorizedException e) {
                    refused = e;
                } catch (IOException stale) {
                    // An advertisement that outlived its port; keep looking.
                }
            }
        }
        if (refused != null) throw refused;
        return null;
    }

    /** Main thread only, like every method below. */
    void start() {
        if (started || nsd == null) return;
        started = true;
        ownAddresses = ownAddresses();
        discover(CONNECT);
        discover(PAIRING);
    }

    void stop() {
        if (!started) return;
        started = false;
        for (NsdManager.DiscoveryListener discovery : active) {
            try {
                nsd.stopServiceDiscovery(discovery);
            } catch (IllegalArgumentException alreadyStopped) {
                // Discovery that failed to start has nothing to stop.
            }
        }
        active.clear();
        toResolve.clear();
        services.clear();
    }

    /** Every advertisement of this kind, the most recently discovered first. */
    List<Service> services(String type) {
        List<Service> matching = new ArrayList<>();
        for (int i = services.size() - 1; i >= 0; i--) {
            if (services.get(i).type.equals(type)) matching.add(services.get(i));
        }
        return matching;
    }

    /** Every place the phone with this identity is advertised, the most recently discovered first. */
    List<Service> candidates(String type, String name) {
        List<Service> matching = new ArrayList<>();
        for (Service service : services(type)) {
            if (service.name.equals(name)) matching.add(service);
        }
        return matching;
    }

    private void discover(String type) {
        NsdManager.DiscoveryListener discovery = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo info) {
                main.post(() -> {
                    if (!started) return;
                    toResolve.add(new Object[]{type, info});
                    resolveNext();
                });
            }

            @Override public void onServiceLost(NsdServiceInfo info) {
                String instance = info.getServiceName();
                main.post(() -> {
                    if (started && remove(type, instance)) listener.onServicesChanged();
                });
            }

            @Override public void onDiscoveryStarted(String serviceType) {
            }

            @Override public void onDiscoveryStopped(String serviceType) {
            }

            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            }

            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }
        };
        active.add(discovery);
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery);
    }

    /** Older Android versions fail a resolve that starts while another is running, so resolve one at a time. */
    @SuppressWarnings("deprecation")
    private void resolveNext() {
        if (resolving || toResolve.isEmpty()) return;
        Object[] next = toResolve.poll();
        String type = (String) next[0];
        resolving = true;
        nsd.resolveService((NsdServiceInfo) next[1], new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                main.post(() -> {
                    resolving = false;
                    resolveNext();
                });
            }

            @Override public void onServiceResolved(NsdServiceInfo info) {
                String host = address(info);
                String instance = info.getServiceName();
                int port = info.getPort();
                main.post(() -> {
                    resolving = false;
                    // This phone's own Wireless debugging is not something to mirror.
                    if (started && host != null && port > 0 && !ownAddresses.contains(host)) {
                        remove(type, instance);
                        services.add(new Service(type, instance, host, port));
                        listener.onServicesChanged();
                    }
                    resolveNext();
                });
            }
        });
    }

    private boolean remove(String type, String instance) {
        boolean removed = false;
        for (int i = services.size() - 1; i >= 0; i--) {
            Service service = services.get(i);
            if (service.type.equals(type) && service.instance.equals(instance)) {
                services.remove(i);
                removed = true;
            }
        }
        return removed;
    }

    /** Prefers IPv4, which is what the other phone's Wireless debugging screen shows. */
    @SuppressWarnings("deprecation")
    private static String address(NsdServiceInfo info) {
        if (Build.VERSION.SDK_INT >= 34) {
            List<InetAddress> addresses = info.getHostAddresses();
            for (InetAddress address : addresses) {
                if (address instanceof Inet4Address) return address.getHostAddress();
            }
            if (!addresses.isEmpty()) return addresses.get(0).getHostAddress();
        }
        InetAddress host = info.getHost();
        return host != null ? host.getHostAddress() : null;
    }

    private static Set<String> ownAddresses() {
        Set<String> own = new HashSet<>();
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface network : interfaces) {
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    own.add(address.getHostAddress());
                }
            }
        } catch (SocketException | RuntimeException unavailable) {
            // Without the list, this phone may show up among the others; nothing worse.
        }
        return own;
    }
}
