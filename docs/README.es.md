# DexPilot

[日本語](../README.md) · [English](../README.en.md) · [한국어](README.ko.md) · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · [Bahasa Indonesia](README.id.md) · [Türkçe](README.tr.md) · **Español**

DexPilot es un módulo de Vector para dispositivos Galaxy con Android 17 (API 37) o posterior. Permite controlar con precisión la optimización DEX durante la instalación y la compilación en segundo plano para equilibrar velocidad de instalación y rendimiento. Instala o actualiza la versión estable desde [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) o [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest).

## Configuración

En Vector (libxposed API 102), activa el módulo, selecciona Android System como ámbito y recarga el framework una vez. Después podrás cambiar los modos desde la pantalla **Modo** de la aplicación.

## Funciones

- **Rápido** — Omite el dexopt al instalar aplicaciones normales y deja la optimización posterior a Android. Se aplica a Google Play, otras tiendas, APK locales y ADB; el primer inicio puede tardar más.
- **Sin compilación anticipada** — Omite tanto el dexopt en la instalación como la compilación automática periódica en segundo plano.
- **Compilar tras la instalación** — Omite el dexopt al instalar y compila el DEX principal en segundo plano cuando Android notifica una instalación exitosa. Si comienza una nueva instalación mientras hay dos compilaciones en paralelo, una se interrumpe y reintenta al terminar. Se omiten APK sin código. Cuando la carga de CPU y la temperatura lo permiten, compila hasta dos apps a la vez aplicando el límite de CPU posterior a la instalación. La cola excluye módulos con recarga en caliente automática de Vector y módulos API 102+ de punto de entrada Java único con soporte de recarga manual en caliente.
- **Aplicaciones** — Muestra el estado dexopt de la ABI principal de las apps instaladas con búsqueda por nombre o paquete y filtro por estado. **Compilar** solicita `speed` para el DEX principal; **Compilar apps parciales y sin compilar** abarca todas ellas sin importar el filtro actual. Puedes detener un lote tras la app actual o reanudarlo si Android lo detiene por límite de tiempo.
- **Notificaciones de compilación** — Muestran el progreso en tiempo real. Los lotes manuales indican el conteo completado, la app actual y una acción para detener tras finalizarla; la compilación automática posterior también muestra notificación (requiere permiso de notificaciones).
- **Aceleración de registro con baja carga** — Permite que el hilo de registro de paquetes use más núcleos durante el registro cuando la CPU reciente tiene margen disponible (actívalo en **Modo**).
- **Omitir espera térmica de instalación** — Omite la pausa de hasta 10 segundos que Samsung añade antes de instalar cuando el dispositivo está caliente (desactivado por defecto).
- **Acelerar guardado de ajustes de paquetes** — Combina escrituras completas pendientes con el guardado del registro y copia en bloque el índice de intent filters; reutiliza IDs de grupo de UID compartidos y, si la estructura coincide y los permisos no cambian, reutiliza el resultado de escritura anterior (desactivado por defecto).
- **Límites de CPU** — Límites independientes para instalación, compilación posterior y compilación por lotes (Predeterminado o hasta el número de núcleos en línea). Al usar perfiles de prioridad ART, afectan también a otras tareas de Android con el mismo perfil. Volver todos a Predeterminado restaura las propiedades previas. Los límites guardados se restauran al reiniciar mientras el módulo esté activo; tras actualizar desde una versión anterior, abre la app una vez para migrarlos.
- **Material You** — Alterna al instante el esquema Material 3 entre Dynamic Color según el fondo de pantalla (activado) y el tema azul predeterminado (desactivado).
- **Licencias de código abierto** — Lista a pantalla completa la app y sus bibliotecas con búsqueda por nombre, licencia o ID y copia del texto completo.

## Compatibilidad y protección contra bootloop

DexKit resuelve dinámicamente los objetivos de hook por función y activa solo aquellas cuya estructura esperada puede verificar, sin comprobaciones fijas de modelo ni hashes fijos del framework. Los inicios normales usan una caché persistente y solo se reanaliza tras actualizar el SO o el firmware. La biblioteca común `xposed-runtime-kit` aporta protección contra fallos y desoptimización.

La **Protección contra bootloop** (`SystemServerCrashGuard`) pausa automáticamente los siete grupos de hooks si `system_server` falla tres veces seguidas en completar el inicio dentro de 600 segundos. Se restablece automáticamente al actualizar el módulo o la compilación del SO, o manualmente desde **Protección contra bootloop → Restablecer protección** en la app para reanudar en el siguiente reinicio o recarga.

## Idiomas compatibles

La interfaz de la app es compatible con 10 idiomas:

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Puedes cambiar el idioma de forma independiente mediante los ajustes de idioma por aplicación de Android 13+ (**Ajustes → Aplicaciones → DexPilot → Idioma**).

## Requisitos, compilación y optimización

- **Requisitos** — Dispositivo Galaxy de 64 bits (`arm64-v8a`) con Android 17 (API 37) o posterior (`minSdk 37` / `targetSdk 37`) y Vector (libxposed API 102)
- **Acceso root** — Necesario para la lista de aplicaciones y los límites de CPU (que emplean `resetprop`).
- **Entorno de compilación** — Android SDK 37.2, Build Tools 37.0.0 y JDK 17+
- **Optimización del APK** — La compilación de lanzamiento usa R8 para reducir código y recursos, apunta únicamente a `arm64-v8a` e incluye solo los 10 idiomas compatibles.

## Licencia y enlaces

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## Apoya el desarrollo

Si este proyecto te resulta útil, puedes apoyar mi trabajo a través de [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Apoya el desarrollo](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)
