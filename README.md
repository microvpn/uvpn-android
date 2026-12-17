# uvpn-android

> [!WARNING]
> uvpn-android is under active development and **not yet ready for
> production use**.

uvpn-android is an OpenVPN-compatible VPN client for Android, built on
[uvpn](https://github.com/microvpn/uvpn) for the control channel and
[libdco](https://github.com/microvpn/libdco)'s userspace data plane. Both are
C and compiled into the app from their own repositories, so the app runs the
same code as the Linux daemon and its test suite. The app layer is Kotlin with
a thin JNI bridge; OpenSSL is linked statically.

## Features

- Imports existing OpenVPN-compatible `.ovpn` profiles, with inline
  credentials and username/password authentication.
- **Several servers in one session**: profiles can be joined into one tunnel,
  each server with its own credentials, status and traffic counters.
- **Mesh** profiles, alongside servers in the same session.
- **Post-quantum key exchange by default** (TLS 1.3 hybrid ML-KEM). For a
  server whose OpenSSL is older than 3.5, a profile's "Allow non-PQC
  handshake" option adds X25519; a server that supports ML-KEM still uses it.
- Pushed routes, `redirect-gateway` and DNS servers; DNS servers pushed for
  specific domains only are not supported, and are ignored and logged.
- A single dark screen with live traffic, and a Quick Settings tile.
- Android 7.0 (API 24) or later.

Not supported yet: TCP, servers without tls-crypt, ciphers other than
AES-256-GCM, net30 topology, compression, proxies, and more than one mesh per
session.

## Building

uvpn and libdco are submodules under `external/`, each pinned to the commit
this app is built and tested with:

```sh
git clone --recurse-submodules https://github.com/microvpn/uvpn-android.git
cd uvpn-android
# or, in an existing clone: git submodule update --init
```

To move to newer uvpn or libdco, check out the wanted commit in
`external/uvpn` or `external/libdco` (`git submodule update --remote` takes
their `main`), build and test, and commit the new pin. `-DUVPN_ROOT=` and
`-DLIBDCO_ROOT=` point CMake at other checkouts instead.

Needs the Android SDK (platform 36, build-tools 36), NDK 27 and CMake 3.22
(all via `sdkmanager`), JDK 17 or later, and Gradle 9.1 or later installed
system-wide (no wrapper is shipped).

```sh
# once: static OpenSSL for every ABI, into prebuilt/ (the tarball is
# checked against a pinned SHA-256)
ANDROID_NDK_HOME=~/Android/Sdk/ndk/<version> bash scripts/build-openssl-android.sh

echo "sdk.dir=$HOME/Android/Sdk" > local.properties
gradle assembleDebug     # -> app/build/outputs/apk/debug/app-debug.apk
```

`gradle bundleRelease` builds a release bundle, signed with the upload key
named in `~/.config/uvpn/upload.properties` (`storeFile`, `storePassword`,
`keyAlias`, `keyPassword`) when that file exists, unsigned otherwise.

### Flavours

A build's name, colours, launcher icon, logo and mode come from a
**flavour**: a folder holding a `flavour.json` and its assets, the same file
every uvpn GUI builds from. `-Pflavour=DIR` (relative to the repo root)
picks one; the default is uvpn's own, `flavour/uvpn`. The build refuses a
file the rules refuse, naming the key at fault.

Android adds an `android` object, which the other platforms ignore:
`package` is the application id a branded build is published under. Only
uvpn's own flavour may leave it out (it keeps `io.uvpn.android`). The icon
and the logo must be PNG files here; the icon square, at least 192 pixels.

```json
{
  "format": 1,
  "id": "example",
  "product": "Example VPN",
  "mode": "managed",
  "assets": { "logo": "logo.png", "icon": "icon.png" },
  "colours": { "accent": "#2F6FEB" },
  "android": {
    "package": "com.example.vpn",
    "provider": "com.example.vpn.StubProvider",
    "sources": "src",
    "native": "native"
  }
}
```

In managed mode a **provider**, the vendor's code, signs the user in to
the organisation's controller and hands the app a profile; the app checks
it, runs the tunnel and shows the account. The protocol and the rules the
app holds a provider to are uvpn's (`docs/PROVIDER.md`, `phost/`), and
the screens its `docs/GUI-CONTRACT.md`, the same in every client. The
flavour names the provider's class (`provider`, which implements
`io.uvpn.android.provider.Provider`) and the folder of its Kotlin sources
(`sources`), which the build compiles in, and optionally the folder of its
native code (`native`): its `CMakeLists.txt` defines a static library
`flavour_native`, linked whole into `libuvpn.so`, with the app's OpenSSL
(`${OPENSSL_DIR}/include`). It shares one symbol space with uvpn, libdco
and OpenSSL: a global name of its own that one of theirs also has fails
the link, so give them a prefix, or make them static. `test/flavour` is an example: a
stub provider that signs in at once, for trying the screens and for the
managed e2e test, not a model of a real one.

## Testing

The end-to-end tests run unprivileged: a headless emulator and stock
OpenVPN-compatible servers (release 2.7.0 or later) share one root-mapped
user namespace. They need `/dev/kvm` and the
`system-images;android-35;google_apis;x86_64` image.

```sh
bash scripts/emulator-e2e-test.sh              # one server: auth, routes, DNS, ping, disconnect
bash scripts/emulator-multiserver-e2e-test.sh  # two servers in one session
bash scripts/build-linux.sh                    # once: uvpn + libdco for Linux, the mesh test's peer
bash scripts/emulator-mesh-e2e-test.sh         # a mesh profile
gradle assembleDebug -Pflavour=test/flavour
bash scripts/emulator-managed-e2e-test.sh      # managed mode: the example flavour's stub provider
bash scripts/ci.sh                             # build + e2e (SKIP_EMULATOR=1 to only build)
```

With `UVPN_DEVICE=<adb serial>` the same scripts drive a real phone instead.
The servers stay in the namespace and the phone reaches them over its Wi-Fi
network (`UVPN_HOST_ADDR` overrides the host's address). The phone must be
awake and unlocked, and its VPN slot is taken over.

## License

uvpn-android is developed and owned by Clavenza Srl and licensed under the
[Mozilla Public License 2.0](COPYING) (see [LICENSING.md](LICENSING.md)).
Contributions are accepted under the [Contributor License Agreement](CLA.md).
