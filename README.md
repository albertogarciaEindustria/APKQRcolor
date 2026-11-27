# ColorBits

Transfiere cualquier archivo (Excel, CSV, PDF, PNG, PowerPoint, Word…) del PC al celular convirtiéndolo en imágenes de colores cifradas.

- **`HTML/index.html`** — codificador. Ábrelo en el navegador, arrastra el archivo al cuadro **FILE**, pon una contraseña y pulsa *Generar*.
  - *Pantalla → cámara*: pulsa **▶ Presentación**; las partes se muestran en bucle a pantalla completa.
  - *Imagen PNG*: descarga las imágenes (una o todas en ZIP) y ábrelas en la app.
- **`APKcode/`** — app Android (Kotlin + CameraX). Lee con la cámara o desde imágenes, une las partes, descifra y guarda el archivo original con su nombre en **Descargas**.
- **GitHub Actions** compila el APK en cada push y lo publica en *Releases*.

## Formato (v1)

| Elemento | Función |
|---|---|
| 4 marcas de esquina 7×7 (tipo QR) | Ubicar el código y corregir perspectiva |
| Líneas de sincronía entre marcas | Contar columnas/filas y afinar la homografía |
| Cabecera blanco/negro ×2 con CRC32 | Parámetros, nº de parte, total de partes, id del archivo |
| Franjas de calibración laterales | Colores de referencia reales (corrige la luz/la pantalla/la cámara) |
| Datos Reed-Solomon intercalados | Corrige celdas mal leídas |
| CRC32 por parte + AES-256-GCM + SHA-256 | Garantiza que el archivo final es idéntico al original |

Cifrado: AES-256-GCM, clave PBKDF2-HMAC-SHA256 (200 000 iteraciones). El archivo se comprime con gzip si conviene.

## Pruebas

`python tools/gen_fixtures.py` genera imágenes de prueba con el codificador real (Edge/Chrome headless);
`gradle testDebugUnitTest` (en `APKcode/`) las decodifica limpias, rotadas, en espejo y con distorsión simulada de cámara.
