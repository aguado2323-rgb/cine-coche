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
    ./gradlew assemblePreview   # ARM64, instalación independiente de prueba
    ./gradlew assembleDebug     # APK para el emulador (x86_64)

Para poder instalar una versión nueva encima de la anterior hay que copiar la clave de firma a `firma/cinecoche.jks`.
Configura VM_STORE_PASSWORD y, si difiere, VM_KEY_PASSWORD en ~/.gradle/gradle.properties.
En Actions usa los secretos VM_KEYSTORE_BASE64, VM_STORE_PASSWORD y opcionalmente VM_KEY_PASSWORD.
La publicación estable requiere firma de producción. Las ramas de desarrollo generan un APK independiente para validación.
No subas la clave al repositorio.

## Probar las versiones de prueba

Fuerza la detención de la otra versión antes de abrir VMCinema Prueba, ya que las dos usan el puerto 8080.
Configura un PIN, concede permisos y escanea los QR de la nueva instalación. Cada versión mantiene sus propios datos.
Abre una película y vuelve a la biblioteca en la tablet. En el mando toca «Volver a ver en la tablet».
Comprueba que se conserva la posición y el estado de pausa. Tras cerrar el proceso, el vídeo se recupera en pausa.
El bloqueo táctil y la fijación de pantalla son distintos. Acepta en Android el aviso de fijación y confirma el estado en el mando.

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



## Viaje activo (1.3)

- Abrir VMCinema inicia una sesión de viaje. No hace falta conectar el cargador; la Wi-Fi local sigue activa al terminar un vídeo o cerrar Safari.
- El mando puede volver a conectarse y elegir otro vídeo. Android o iOS pueden desconectar la Wi-Fi por sus políticas de ahorro; conserva el permiso para volver a abrir la pantalla de la tablet y, si es necesario, vuelve a seleccionar la red en Ajustes del iPhone.
- En **Viaje y tablet** se puede mantener disponible el mando con la pantalla apagada (activado inicialmente). Esto mantiene despierto el procesador y consume batería. Desactívalo si prefieres ahorrar, aunque la reconexión con pantalla apagada puede demorarse.
- El temporizador pausa al vencer o para al terminar el vídeo. Nunca desconecta el mando.
- **Finalizar viaje** guarda el progreso, detiene el vídeo, desbloquea la tablet, cierra VMCinema y apaga su red Wi-Fi Direct. También está en la notificación de Android. Volver a abrir la app empieza otra sesión.
- Brillo de la ventana de VMCinema, silenciar, avisos de batería y carga se controlan desde el mando. El modo automático de brillo usa el ajuste del sistema.
- Pruebas necesarias en dispositivo: conexión tras acabar un vídeo, iPhone bloqueado y desbloqueado, tablet con pantalla apagada, finalización explícita y nuevo viaje, red sin internet.
- Si no hay clave de producción, la compilación de prueba usa el paquete separado y la firma de depuración de CI. Puede ser necesario desinstalar la prueba anterior si la firma es distinta; no desinstales la aplicación original.


## Mando, biblioteca y selección para el viaje (1.4)

- En iPhone, la pestaña **Mando** reúne los controles principales. En Películas, Cola y Listas queda un control compacto del vídeo que está puesto.
- Marca películas como favoritas desde su ficha o el mando. La biblioteca permite filtrar favoritos, vídeos vistos recientemente y vídeos pendientes. El historial conserva hasta 50 títulos y se guarda en la tablet.
- **Preparar un viaje** ofrece duraciones de 15 minutos a 4 horas, con toda la biblioteca o solo favoritos. Propone una combinación de vídeos de duración conocida que cabe en el tiempo elegido. Prioriza favoritos y contenido menos reciente cuando hay varias opciones similares.
- La selección se muestra antes de sustituir la cola existente; al confirmarla empieza el primer vídeo. La selección se detiene al acabarse la cola (sin modificar las preferencias normales de repetición y continuación). El mando sigue activo.
- La duración de la cola se muestra como estimación de los vídeos pendientes. Se indican los que aún no tienen duración calculada.
- Las pruebas del mando, selector de duración y política de sesión forman parte del workflow de compilación Android.

## 1.5 · Enviar desde el iPhone

En Películas, pulsa Enviar vídeo a la tablet y mantén Safari abierto hasta la confirmación. Usa la red propia de la tablet. El envío local por HTTP usa la clave del mando. Se acepta un vídeo a la vez de hasta 8 GiB, con 256 MiB de margen libre. Se guarda en Movies/VMCinema sin sustituir archivos. Si estás viendo otra carpeta, selecciona Toda la tablet. Android debe reconocer la pista de vídeo. Una interrupción requiere reiniciar el envío.

La biblioteca permite ordenar por fecha de modificación y filtrar vídeos de hasta 15 minutos. Viaje y tablet permite limitar el volumen del mando. Los controles externos de Android pueden cambiar el volumen fuera de VMCinema.
