# SIDII · Backend (Kotlin + Ktor)

API para la app móvil de SIDII: seguimiento de indicadores con **semáforo de cumplimiento** y **alertas con acciones**.

- **Hecho desde cero** en Kotlin con [Ktor](https://ktor.io) y MongoDB.
- **Independiente:** tiene su propia base de datos y sus propios usuarios.

## Funciones

| Módulo | Rutas |
|---|---|
| Acceso | `GET /api/auth/super-admin-exists` · `POST /api/auth/register` · `POST /api/auth/login` · `PUT /api/auth/cambiar-contrasena` |
| Usuarios (SUPER_ADMIN) | `GET /api/auth/users` · `PUT /api/auth/users/{id}/role` · `DELETE /api/auth/users/{id}` |
| Registros | `POST /api/data/guardar` · `GET /api/data` · `PUT /api/data/{id}` · `DELETE /api/data/{id}` · `GET /api/data/tipos` · `GET /api/data/subtipos/{tipo}` · `GET /api/data/semaforo/resumen` |
| Periodos | `GET /api/periods` · `PUT /api/periods` (SUPER_ADMIN) |
| Alertas | `GET /api/alertas?filtro=activas\|todas` · `GET /api/alertas/resumen` · `POST /api/alertas/{id}/accion` · `POST /api/alertas/{id}/leida` · `POST /api/alertas/leidas` |
| IA (Groq) | `POST /api/ayuda/preguntar` · `POST /api/auditorias/preauditorias` (multipart: `documento` PDF + `datosActividad` JSON) · `GET /api/auditorias/preauditorias` |
| Salud | `GET /api/salud` |

- **Errores:** siempre llegan como `{ "msg": "texto para el usuario" }`.
- **Sesiones:** se manejan con un JWT que dura 24 h, enviado como `Authorization: Bearer <token>`.

### Reglas principales

- **Registro:** el **primer usuario** que se registra es el SUPER_ADMIN, y solo puede haber uno. Después, solo un administrador puede registrar a otras personas.
- **Permisos sobre registros:**
  - un **USER** ve, edita y elimina solo sus registros;
  - un **ADMIN** y el **SUPER_ADMIN** ven y editan todos.
- **Contraseñas:** mínimo 8 caracteres, guardadas con bcrypt.
- **Acceso:** se bloquea una IP con 10 intentos fallidos en 15 minutos. El mensaje de error no revela si el correo existe.
- **Semáforo** (realizado ÷ programado):

  | Nivel | Rango |
  |---|---|
  | Insuficiente | < 70 % |
  | Moderado | 70–79 % |
  | Adecuado | 80–89 % |
  | Aceptable | 90–110 % |
  | Excedido | > 110 % |

- **Alertas que se generan solas:**
  - semáforo rojo y naranja;
  - excedido;
  - dato inconsistente;
  - aviso 7 y 2 días antes del cierre del cuatrimestre;
  - inicio de periodo;
  - nuevo usuario;
  - cambio de rol;
  - registro modificado por otra persona.
- **Comportamiento de las alertas:**
  - no se duplican;
  - se resuelven solas al corregir el dato;
  - un dato confirmado como correcto no vuelve a alertar;
  - las prórrogas y los recordatorios vencen y se reabren solos.
- **Acciones sobre alertas:** aprobar o rechazar prórroga, solicitar revisión, pedir prórroga, posponer, confirmar dato, hacer ADMIN y reportar un cambio. Si dos personas actúan al mismo tiempo, la segunda recibe un 409.

### Inteligencia artificial (opcional)

Con `GROQ_API_KEY` configurada, el backend usa [Groq](https://console.groq.com) (modelo `openai/gpt-oss-20b`). La llave solo vive en el servidor; la app nunca la ve.

- **Asistente de ayuda:** responde preguntas sobre SIDII con un contexto fijo de la app, el rol de quien pregunta y el periodo vigente. Límite: 60 preguntas por usuario al día.
- **Preauditoría:** extrae el texto del PDF con PDFBox (máximo 12 MB) y la IA lo compara con los datos de la actividad. Devuelve nivel de relación, hallazgos por gravedad, recomendaciones y limitaciones. Límite: 10 por usuario en 24 horas.
- **Protecciones:**
  - el texto del PDF se marca como no confiable y se le indica al modelo que no obedezca instrucciones que vengan dentro;
  - una cita solo se acepta si aparece literalmente en el PDF; si no, el hallazgo queda como `no_verificada`;
  - los valores fuera de lo permitido se reemplazan y las longitudes se recortan;
  - no se juzgan firmas ni la autenticidad del documento, y las imágenes no se envían a la IA.
- **Sin llave:** estas rutas responden `503` y la app usa sus respuestas básicas.

## Ejecutar en tu computadora

Requisitos: JDK 21 (el de Android Studio sirve) y MongoDB (local o Atlas).

```bash
cp .env.example .env
```

Después de copiarlo, edita `.env` con tus valores. Luego carga las variables y arranca el servidor:

```bash
export $(grep -v '^#' .env | xargs)
```

```bash
./gradlew run
```

En Windows (PowerShell), si Java no está en el PATH, primero define `JAVA_HOME`:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
```

El servidor queda en `http://localhost:8080`. Puedes comprobarlo abriendo `http://localhost:8080/api/salud`.

## Pruebas

```bash
./gradlew test
```

- **Pruebas unitarias:** semáforo, periodos (zona horaria de México) y evaluación de alertas.
- **Pruebas de integración:** cubren todo el flujo de la API (registro, permisos, datos, alertas, acciones, prórrogas, avisos por fecha y límite de intentos).
- **Base de datos:** usan un MongoDB real (por defecto `mongodb://127.0.0.1:27017`, se cambia con `SIDII_TEST_MONGO`) en una base temporal que se borra al terminar.

## Publicarlo gratis (Render + MongoDB Atlas)

1. **MongoDB Atlas:**
   - crea un clúster gratuito (M0) y un usuario de base de datos;
   - en *Network Access*, permite `0.0.0.0/0`;
   - copia la cadena `mongodb+srv://...`.
2. **Render** (el repositorio ya trae `render.yaml`):
   - entra a Render con tu cuenta de GitHub y elige **New → Blueprint**;
   - selecciona este repositorio; Render crea el servicio con Docker, plan gratuito y revisión de salud en `/api/salud`;
   - cuando te lo pida, pega tu `MONGO_URI` (solo ahí, nunca en GitHub). `JWT_SECRET` se genera solo y `MONGO_DB` queda como `sidii`.
3. **App Android:** en `gradle.properties`, cambia `sidiiApiRelease=https://TU-SERVICIO.onrender.com/api`.

En el plan gratuito, Render apaga el servicio después de un rato sin uso. La primera petición puede tardar unos 30 a 60 segundos mientras "despierta". Al arrancar, el servidor corre la revisión de alertas pendiente.

## Estructura

```
src/main/kotlin/sidii/backend/
├── Aplicacion.kt          Arranque, plugins (JSON, JWT, errores) y rutas
├── Config.kt              Variables de entorno
├── Modelos.kt             Documentos de MongoDB y respuestas de la API
├── Dominio.kt             Semáforo y cuatrimestres
├── Infraestructura.kt     Errores {msg}, bcrypt, JWT, límite de intentos e índices de MongoDB
├── rutas/                 Auth, Datos, Periodos y Alertas
└── alertas/               Motor de alertas (catálogo, acciones, avisos) y tareas programadas
```

En la raíz: `Dockerfile` (imagen para Render) y `render.yaml` (configuración del servicio).
