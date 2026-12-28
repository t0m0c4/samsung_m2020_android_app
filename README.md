# Samsung M2020 Android Print App

A lightweight, standalone Android app for printing PDF documents directly to a **Samsung Xpress M2020 Series** laser printer over **USB-C (OTG)** or **Wi-Fi (Raw TCP Port 9100)**—without needing Samsung's legacy print service plugin.

## Features

- **Native QPDL v3 / SPL3 Encoder (`Algo 0x11`)**: Pure-Kotlin implementation of Samsung's M2020 raster protocol (600 × 600 DPI, 128-row bands, exact M2020 band widths for Letter, A4, Legal, Executive, B5, and A5).
- **Direct USB-C Printing**: Claims USB Printer Class interface (`04E8:3321` / generic class 7), queries IEEE 1284 Device ID & live port status (Ready / Paper Empty / Error), and streams 16 KB bulk transfers directly to the printer.
- **Ephemeral Wi-Fi Printing (Port 9100)**: Fast hybrid discovery via Android `NsdManager` (mDNS/Bonjour) + parallel `/24` port-9100 sweep, plus manual IP entry. **No printer IP addresses or network settings are ever saved** to disk, `SharedPreferences`, or Android backup.
- **Low-Memory 600 DPI PDF Renderer**: Streams pages band-by-band using Android's `PdfRenderer` with Floyd-Steinberg dithering (for photos & graphics) or sharp text threshold, page range selection, copies, landscape auto-rotation, toner saver (EconoMode), print density control (1–5), and a built-in calibration test page.
- **Android PrintService + Share/Open Support**: Pick any PDF inside the app, open/share PDFs directly from other apps, or enable **M2020 USB Print** in *Settings → Printing*.

## Building from Source

Requires Android SDK (API 36) and JDK 17+.

```bash
./gradlew testDebugUnitTest assembleDebug
```

### Signed Release Build

Create a local `keystore.properties` (gitignored) in the project root:

```properties
storeFile=/path/to/release.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

Then build:

```bash
./gradlew assembleRelease
```

## Protocol Credit

QPDL v3 framing, M2020 band-width table, and compression algorithm `0x11` are based on the open-source [OpenPrinting SpliX](https://github.com/OpenPrinting/splix) driver specifications.
