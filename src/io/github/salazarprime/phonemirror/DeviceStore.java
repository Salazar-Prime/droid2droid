package io.github.salazarprime.phonemirror;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

/** The phones this app has been set up to mirror, and the one ADB identity it shows them. */
final class DeviceStore {
    static final class Device {
        /** Wireless debugging identity, constant while the port and address change; null for a fixed address. */
        String guid;
        String name;
        String host;
        int port;
        /** Play that phone's sound here while mirroring. */
        boolean audio;

        String id() {
            return guid != null ? guid : host + ":" + port;
        }
    }

    private static final String PREFERENCES = "devices";
    private static final String KEY_DEVICES = "devices";
    private static AdbKey identity;

    private final SharedPreferences preferences;

    DeviceStore(Context context) {
        preferences = context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    /**
     * This app's ADB key, created on first use and kept in private storage. Generating it
     * takes a moment, so call this off the main thread.
     */
    static synchronized AdbKey identity(Context context) throws IOException, GeneralSecurityException {
        if (identity == null) {
            identity = AdbKey.loadOrCreate(new File(context.getApplicationContext().getFilesDir(), "adb-key.pk8"));
        }
        return identity;
    }

    /** The label the other phone shows for this app under "Paired devices". */
    static String identityName() {
        return "phone-mirror@" + Build.MODEL.replaceAll("[^A-Za-z0-9._-]", "-");
    }

    List<Device> all() {
        List<Device> devices = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences.getString(KEY_DEVICES, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                Device device = new Device();
                device.guid = item.has("guid") ? item.getString("guid") : null;
                device.name = item.getString("name");
                device.host = item.getString("host");
                device.port = item.getInt("port");
                device.audio = item.optBoolean("audio", false);
                devices.add(device);
            }
        } catch (JSONException damaged) {
            // An unreadable list is treated as empty; pairing again restores it.
        }
        return devices;
    }

    Device find(String id) {
        for (Device device : all()) {
            if (device.id().equals(id)) return device;
        }
        return null;
    }

    /** Adds the device, or replaces the saved one with the same identity. */
    void save(Device device) {
        List<Device> devices = all();
        boolean replaced = false;
        for (int i = 0; i < devices.size(); i++) {
            if (devices.get(i).id().equals(device.id())) {
                devices.set(i, device);
                replaced = true;
            }
        }
        if (!replaced) devices.add(device);
        write(devices);
    }

    void remove(String id) {
        List<Device> devices = all();
        for (int i = devices.size() - 1; i >= 0; i--) {
            if (devices.get(i).id().equals(id)) devices.remove(i);
        }
        write(devices);
    }

    private void write(List<Device> devices) {
        JSONArray array = new JSONArray();
        try {
            for (Device device : devices) {
                JSONObject item = new JSONObject();
                if (device.guid != null) item.put("guid", device.guid);
                item.put("name", device.name);
                item.put("host", device.host);
                item.put("port", device.port);
                item.put("audio", device.audio);
                array.put(item);
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        preferences.edit().putString(KEY_DEVICES, array.toString()).apply();
    }
}
