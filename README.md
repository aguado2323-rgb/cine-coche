# Cine Coche

Reproductor de vídeo para una tablet Android que va en el coche. Usa el motor de VLC (libVLC), se puede bloquear
la pantalla y se maneja desde el navegador de un iPhone, sin internet y sin instalar nada en el teléfono.

## Cómo está hecho

- `Library`: busca los vídeos en la memoria de la tablet y prepara las miniaturas. No incluye la carpeta de la cámara (`DCIM`).
- `Core`: reproductor, cola, listas, bloqueo y órdenes del mando.
- `MainActivity`, `LockView`, `PinPad`: pantalla de la tablet.
- `RemoteService`: crea la wifi propia de la tablet (Wi-Fi Direct, red `DIRECT-tv-CineCoche`) y mantiene vivo el mando.
- `HttpServer`: sirve `assets/mando.html` en el puerto 8080. Exige la clave que va en el código QR.
- `assets/mando.html`: el mando del iPhone y también la biblioteca de la tablet (`?tablet=1`).

## Compilar

Hace falta JDK 17 o posterior y el SDK de Android 36.

    ./gradlew assembleRelease   # APK para la tablet (arm64)
    ./gradlew assembleDebug     # APK para el emulador (x86_64)

Para poder instalar una versión nueva encima de la anterior hay que copiar la clave de firma a `firma/cinecoche.jks`.
Esa clave no se sube al repositorio.
