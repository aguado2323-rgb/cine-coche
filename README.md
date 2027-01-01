# VMCinema

Reproductor de vídeo para una tablet Android que va en el coche. Usa el motor de VLC (libVLC), se puede bloquear
la pantalla y se maneja desde el navegador de un iPhone, sin internet y sin instalar nada en el teléfono.

## Cómo está hecho

- `Library`: busca los vídeos en la memoria de la tablet y prepara las miniaturas. Busca en toda la tablet, menos en la cámara (`DCIM`), o solo en la carpeta que se elija.
- `Core`: reproductor, cola, listas, bloqueo y órdenes del mando.
- `MainActivity`, `LockView`, `PinPad`: pantalla de la tablet.
- `RemoteService`: crea la wifi propia de la tablet (Wi-Fi Direct, red `DIRECT-tv-VMCinema`) y mantiene vivo el mando.
- `HttpServer`: sirve `assets/mando.html` en el puerto 8080. Exige la clave que va en el código QR.
- `assets/mando.html`: el mando del iPhone y también la biblioteca de la tablet (`?tablet=1`).

## Compilar

Hace falta JDK 17 o posterior y el SDK de Android 36.

    ./gradlew assembleRelease   # APK para la tablet (arm64)
    ./gradlew assembleDebug     # APK para el emulador (x86_64)

Para poder instalar una versión nueva encima de la anterior hay que copiar la clave de firma a `firma/cinecoche.jks`.
Esa clave no se sube al repositorio.

## Instalar y usar

1. Abre el APK en la tablet y permite instalar aplicaciones de ese origen.
2. Elige un PIN y concede los tres permisos que pide la app. En Android 15, si «Mostrar sobre otras aplicaciones»
   sale desactivado: Ajustes > Aplicaciones > VMCinema > ⋮ > «Permitir ajustes restringidos».
3. En «Películas», toca «Cambiar carpeta» si quieres cargar solo las de una carpeta concreta.
4. En «Conectar iPhone», escanea los dos códigos con la cámara del iPhone.
5. Pon una película y toca «Bloquear». La primera vez acepta el aviso de Android para fijar la app.
6. Para desbloquear: desde el iPhone, o en la tablet manteniendo 2 segundos el candado de arriba a la derecha y escribiendo el PIN.

La wifi de la tablet tiene que estar encendida, aunque no haya ninguna red cerca.

## Consumo del mando en el iPhone

El mando solo consulta el estado de la tablet cuando la página está visible. Al salir a otra app, cerrar el mando o bloquear el iPhone, se cancelan las consultas automáticas; al volver, se actualiza el estado. La película se reproduce directamente en la tablet y no depende del navegador del iPhone.

La red `DIRECT-tv-VMCinema` puede seguir apareciendo conectada en iOS: la asociación Wi-Fi la administra el sistema operativo, no la página. No se desconecta la red de la tablet al ocultar el mando.

Pruebas del ciclo de vida del mando: `node --test tests/mando-lifecycle.test.cjs`.
