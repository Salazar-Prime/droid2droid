# Sourced by build.sh and tests/test.sh. Fetches the pinned third-party files this app
# needs into the ignored .deps directory and verifies every checksum.
# Expects MIRROR_DIR to be set; PHONE_MIRROR_DEPS_DIR moves the directory elsewhere.

MIRROR_DEPS="${PHONE_MIRROR_DEPS_DIR:-$MIRROR_DIR/.deps}"
BCPROV_JAR="$MIRROR_DEPS/bcprov-jdk18on-1.83.jar"
BCTLS_JAR="$MIRROR_DEPS/bctls-jdk18on-1.83.jar"
BCUTIL_JAR="$MIRROR_DEPS/bcutil-jdk18on-1.83.jar"
BOUNCY_CASTLE="$BCPROV_JAR:$BCTLS_JAR:$BCUTIL_JAR"
# Must match ScrcpySession.SERVER_VERSION: the server refuses a client of any other version.
SCRCPY_SERVER="$MIRROR_DEPS/scrcpy-server-v3.3.4"

mirror_dependency() {
  local target="$1" url="$2" expected="$3" actual
  if [[ ! -f "$target" ]]; then
    /usr/bin/curl --fail --location --silent --show-error "$url" -o "$target.download"
    mv "$target.download" "$target"
  fi
  actual="$(shasum -a 256 "$target" | awk '{print $1}')"
  [[ "$actual" == "$expected" ]] || { printf 'Dependency checksum mismatch: %s\n' "$target" >&2; exit 1; }
}

mkdir -p "$MIRROR_DEPS"
mirror_dependency "$BCPROV_JAR" \
  'https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk18on/1.83/bcprov-jdk18on-1.83.jar' \
  '82cf3a2af766c3bc874f6d36b9f20a8b99a8f09762dc776e8a227a45d8daaafb'
mirror_dependency "$BCTLS_JAR" \
  'https://repo.maven.apache.org/maven2/org/bouncycastle/bctls-jdk18on/1.83/bctls-jdk18on-1.83.jar' \
  '0d1fd6b6fba6c44d4594d8be3f6888b00e2f1a00a3a6ee64b65b9be1e8291266'
mirror_dependency "$BCUTIL_JAR" \
  'https://repo.maven.apache.org/maven2/org/bouncycastle/bcutil-jdk18on/1.83/bcutil-jdk18on-1.83.jar' \
  'ee7d0eb4e74de70a735f7fb36b604dd5c6ad35720d50b914604db042114a0185'
mirror_dependency "$SCRCPY_SERVER" \
  'https://github.com/Genymobile/scrcpy/releases/download/v3.3.4/scrcpy-server-v3.3.4' \
  '8588238c9a5a00aa542906b6ec7e6d5541d9ffb9b5d0f6e1bc0e365e2303079e'
