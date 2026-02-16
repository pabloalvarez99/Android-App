# Now — Architecture & Implementation Guide

> App mínima de estado en tiempo real. Un usuario, una frase corta, todos la ven al instante.
> Sin historial, sin likes, sin imágenes, sin cuentas sociales. Solo el momento presente.

**Stack:** Rust/WASM → Cloudflare Workers + Durable Objects · Kotlin/Jetpack Compose · OkHttp WebSocket

---

## Tabla de contenidos

1. [Arquitectura general](#1-arquitectura-general)
2. [Diseño del Durable Object](#2-diseño-del-durable-object)
3. [Protocolo WebSocket](#3-protocolo-websocket)
4. [Endpoints REST](#4-endpoints-rest)
5. [Estructura del proyecto backend](#5-estructura-del-proyecto-backend)
6. [Esqueleto de código Rust/WASM](#6-esqueleto-de-código-rustwasm)
7. [Wrangler configuration](#7-wrangler-configuration)
8. [Estructura del proyecto Android](#8-estructura-del-proyecto-android)
9. [Esqueleto de código Android](#9-esqueleto-de-código-android)
10. [Tests mínimos](#10-tests-mínimos)
11. [Despliegue y pruebas locales](#11-despliegue-y-pruebas-locales)
12. [Valores de configuración y secretos](#12-valores-de-configuración-y-secretos)
13. [Riesgos, límites del free tier y plan de migración](#13-riesgos-límites-del-free-tier-y-plan-de-migración)
14. [Checklist Play Store](#14-checklist-play-store)

---

## 1. Arquitectura general

### Diagrama de componentes

```
┌─────────────────────────────────────────────────────────────────────┐
│                         CLOUDFLARE EDGE                             │
│                                                                     │
│  ┌───────────────────────────────────────┐                         │
│  │        Cloudflare Worker              │                         │
│  │   (Rust → WASM, HTTP/WS router)       │                         │
│  │                                       │                         │
│  │  GET /bootstrap  ──────────────────►  │──── stub.fetch() ──┐   │
│  │  GET /state/:id  ──────────────────►  │──── stub.fetch() ──┤   │
│  │  GET /ws (WS upgrade) ─────────────►  │──── stub.fetch() ──┤   │
│  └───────────────────────────────────────┘                    │   │
│                                                                ▼   │
│                                     ┌──────────────────────────────┐│
│                                     │      Durable Object          ││
│                                     │  Clase:   NowState           ││
│                                     │  Binding: NOW_DO             ││
│                                     │  Nombre:  "global"           ││
│                                     │                              ││
│                                     │  ┌─ In-memory (hot) ──────┐ ││
│                                     │  │ HashMap<uid, UserState> │ ││
│                                     │  │ loaded: bool            │ ││
│                                     │  └────────────────────────┘ ││
│                                     │                              ││
│                                     │  ┌─ DO Storage (persist) ─┐ ││
│                                     │  │ key: "users"           │ ││
│                                     │  │ val: HashMap JSON      │ ││
│                                     │  └────────────────────────┘ ││
│                                     │                              ││
│                                     │  ┌─ Hibernation API ──────┐ ││
│                                     │  │ state.get_web_sockets()│ ││
│                                     │  │ websocket_message()    │ ││
│                                     │  └────────────────────────┘ ││
│                                     └──────────────────────────────┘│
└─────────────────────────────────────────────────────────────────────┘
          ▲  HTTPS / WSS                          ▲  HTTPS / WSS
          │                                       │
┌─────────┴──────────┐              ┌─────────────┴──────────┐
│  Android Client 1   │              │  Android Client N       │
│  OkHttp WebSocket   │   broadcast  │  OkHttp WebSocket       │
│  Retrofit (REST)    │ ◄─────────── │  Retrofit (REST)        │
│  EncryptedSharedPr  │              │  EncryptedSharedPr      │
└────────────────────┘              └────────────────────────┘
```

**Nota KV:** Cloudflare KV **no se usa**. El DO tiene su propio storage interno suficiente para todos los estados. KV añadiría complejidad sin beneficio a esta escala.

### Flujo de datos completo: arranque → broadcast WebSocket

```
1. ARRANQUE — Generar o recuperar identidad anónima
   ┌─ ClientIdManager.getOrCreate()
   │   ├─ Lee UUID de EncryptedSharedPreferences (AES256-GCM)
   │   └─ Si no existe: UUID.randomUUID().toString() → persiste → devuelve

2. BOOTSTRAP REST — Carga inicial rápida antes del WebSocket
   ┌─ Retrofit: GET /bootstrap
   │   Header: X-Client-Id: <uuid>
   ├─ Worker: valida UUID (regex UUID v4), hace stub.fetch() al DO global
   ├─ DO: si !loaded → state.storage().get("users") → loaded = true
   ├─ DO: devuelve JSON snapshot {version, ws_url, states:[...]}
   └─ ViewModel: actualiza StateFlow → Compose recompone con estado inicial

3. CONEXIÓN WEBSOCKET — Canal de tiempo real
   ┌─ OkHttp: GET /ws + "Upgrade: websocket" + "X-Client-Id: <uuid>"
   ├─ Worker: valida UUID, delega a stub.fetch() con request original
   ├─ DO.fetch("/ws"): WebSocketPair::new()
   │   ├─ state.accept_web_socket_with_tags(&server, &[client_id])
   │   ├─ server.send(snapshot JSON) — estado actual al conectarse
   │   └─ Response::from_websocket(client) → 101 Switching Protocols
   └─ OkHttp: onOpen() → conexión establecida

4. USUARIO ACTUALIZA SU ESTADO
   ┌─ UI: OutlinedTextField + botón → viewModel.updateStatus("haciendo algo")
   ├─ ViewModel → repository.sendUpdate(text)
   └─ OkHttp.send: {"type":"update","text":"haciendo algo"}

5. DO PROCESA EL UPDATE (Hibernation API callback)
   ┌─ DO.websocket_message(ws, msg)
   ├─ Identifica user_id: ws.get_tags()[0]
   ├─ validate_text(text): trim, not empty, max 140 chars
   ├─ self.users.insert(user_id, UserState { text, ts: Date::now() })
   ├─ self.persist().await → state.storage().put("users", &self.users)
   └─ Broadcast:
       for ws in self.state.get_web_sockets():
           ws.send_with_str(state_update_json)

6. TODOS LOS CLIENTES RECIBEN EL BROADCAST
   ┌─ OkHttp.onMessage(text) → Json.decodeFromString<ServerMessage>
   ├─ Repository emite a SharedFlow
   ├─ NowRepository: merge StateUpdate en _states MutableStateFlow
   ├─ ViewModel.states (StateFlow) emite nuevo valor
   └─ Compose: LazyColumn recompone automáticamente
```

---

## 2. Diseño del Durable Object

**Nombre de clase:** `NowState`
**Binding name:** `NOW_DO`
**Instancia:** `id_from_name("global")` — única instancia global

### Estructura de estado exacta (Rust)

```rust
/// Estado de un usuario individual — se persiste en DO storage.
#[derive(Serialize, Deserialize, Clone, Default)]
pub struct UserState {
    pub text: String,  // Frase del usuario, max 140 chars UTF-8
    pub ts:   u64,     // Unix timestamp en milisegundos
}

/// Durable Object — fuente única de verdad.
#[durable_object]
pub struct NowState {
    state:  State,                       // Handle al runtime del DO
    env:    Env,                         // Bindings y variables de entorno
    users:  HashMap<String, UserState>,  // Cache en memoria: user_id → state
    loaded: bool,                        // ¿Estado cargado desde storage?
}
// La clave en DO storage es: "users"
// El valor es: HashMap<String, UserState> serializado como JSON
// Tamaño estimado: ~200 bytes/usuario → 128KB límite ≈ ~640 usuarios sin comprimir
// (en práctica mucho más con textos cortos)
```

### Lifecycle

| Fase | Qué ocurre |
|------|-----------|
| **Creación** | CF crea el DO la primera vez que el Worker hace `stub.fetch()`. `new(state, env)` es llamado. `users` = vacío, `loaded = false`. |
| **Primera request** | `ensure_loaded()` ejecuta `state.storage().get("users")`. Si hay datos → `loaded = true`. |
| **Operación normal** | DO en memoria, todas las reads son O(1) sobre el HashMap. Writes persisten a storage. |
| **Hibernación WS** | Con Hibernation API, CF serializa el DO cuando no hay actividad de CPU. Las conexiones WS se mantienen vivas. Cada mensaje activa el DO que rehidrata si es necesario. |
| **Eviction completa** | Si no hay WS activos, el DO puede ser evictado. Al reconectarse, la primera `fetch()` hace `ensure_loaded()` automáticamente. |

### Estrategia de concurrencia

El DO es **single-threaded por diseño de Cloudflare**:
- Solo un `websocket_message` o `fetch` se procesa a la vez.
- La secuencia leer → modificar → escribir es implícitamente atómica.
- **No se necesita mutex, RwLock ni transacciones**.
- Actualizaciones concurrentes: CF encola los mensajes. "Last write wins" por user_id.

### Límites relevantes

| Recurso | Límite | Impacto en Now |
|---------|--------|----------------|
| DO storage value size | 128 KB | Aprox. 640 usuarios por entry. Si supera, particionar. |
| DO storage total | 1 GB (paid) | No relevante a esta escala |
| WS conexiones por DO | ~32,768 | Suficiente para escala inicial |
| CPU por request | 30s (paid) | El broadcast de 1000 usuarios tarda <5ms |

---

## 3. Protocolo WebSocket

**Endpoint:** `wss://now-api.<subdomain>.workers.dev/ws`
**Header requerido en upgrade HTTP:** `X-Client-Id: <uuid-v4>`

El UUID en el header ES la identidad. El DO tagea la conexión WS con ese UUID via Hibernation API.

### Mensajes Cliente → Servidor

#### `update` — Actualizar mi estado
```json
{ "type": "update", "text": "trabajando en el proyecto Now" }
```
- `text`: string, 1–140 caracteres UTF-8 (trim automático). Si viola → error 4001.

#### `ping` — Keepalive (cada 25s)
```json
{ "type": "ping" }
```

---

### Mensajes Servidor → Cliente

#### `snapshot` — Estado completo (enviado al conectar)
```json
{
  "type": "snapshot",
  "states": [
    { "user_id": "550e8400-e29b-41d4-a716-446655440000", "text": "comiendo tacos",  "ts": 1700000000000 },
    { "user_id": "6ba7b810-9dad-11d1-80b4-00c04fd430c8", "text": "debugging",       "ts": 1700000001000 }
  ]
}
```

#### `state_update` — Broadcast cuando alguien actualiza
```json
{
  "type": "state_update",
  "user_id": "550e8400-e29b-41d4-a716-446655440000",
  "text": "ahora leyendo",
  "ts": 1700000005000
}
```
Se envía a **todos** los clientes conectados incluyendo al emisor (sirve como ACK implícito).

#### `pong`
```json
{ "type": "pong" }
```

#### `error`
```json
{ "type": "error", "code": 4001, "msg": "text exceeds 140 characters" }
```

### Códigos de error

| Código | Causa | Acción |
|--------|-------|--------|
| `4001` | `text` vacío o > 140 chars | No cierra conexión. Cliente reintenta. |
| `4002` | `X-Client-Id` ausente o UUID inválido | Cierra conexión durante upgrade (HTTP 400). |
| `4003` | Tipo de mensaje desconocido | No cierra conexión. |
| `4004` | JSON malformado | No cierra conexión. |

### Política de reconexión Android (backoff exponencial con jitter)

```
delay(n) = min(1000 * 2^n, 30000) ms  +  jitter(0..delay(n)/2) ms

Intento 0: ~1s    + jitter(0..500ms)
Intento 1: ~2s    + jitter(0..1s)
Intento 2: ~4s    + jitter(0..2s)
Intento 3: ~8s    + jitter(0..4s)
Intento 4: ~16s   + jitter(0..8s)
Intento 5+: 30s   + jitter(0..15s)   ← max
```

Al reconectar: primero `GET /bootstrap` (estado fresco) → luego abrir WS.

---

## 4. Endpoints REST

### Headers requeridos

| Header | Valor | Requerido en |
|--------|-------|-------------|
| `X-Client-Id` | UUID v4 del cliente | Todos los endpoints |
| `Content-Type` | `application/json` | Solo POST (no usado en versión mínima) |

---

### `GET /bootstrap`

Carga inicial del estado antes de abrir WebSocket.

**Request:**
```http
GET /bootstrap HTTP/1.1
Host: now-api.<subdomain>.workers.dev
X-Client-Id: 550e8400-e29b-41d4-a716-446655440000
```

**Response 200:**
```json
{
  "version": "1.0.0",
  "ws_url": "wss://now-api.<subdomain>.workers.dev/ws",
  "states": [
    { "user_id": "550e8400-...", "text": "debugging", "ts": 1700000000000 }
  ]
}
```

**Response 400** (UUID inválido):
```json
{ "error": "invalid_client_id" }
```

---

### `GET /state/:user_id` (opcional)

Estado puntual de un usuario. Útil para deep links o notificaciones.

**Request:**
```http
GET /state/550e8400-e29b-41d4-a716-446655440000
X-Client-Id: 6ba7b810-9dad-11d1-80b4-00c04fd430c8
```

**Response 200:**
```json
{ "user_id": "550e8400-...", "text": "debugging", "ts": 1700000000000 }
```

**Response 404:**
```json
{ "error": "user_not_found" }
```

---

### `GET /ws` — Upgrade WebSocket

Ver Sección 3. El Worker delega al DO con el request original (preserva headers).

```http
GET /ws HTTP/1.1
Host: now-api.<subdomain>.workers.dev
Upgrade: websocket
Connection: Upgrade
X-Client-Id: 550e8400-e29b-41d4-a716-446655440000
```

**Response:** `101 Switching Protocols`

---

## 5. Estructura del proyecto backend

```
backend/
├── Cargo.toml                   # Dependencias Rust
├── Cargo.lock
├── wrangler.toml                # Configuración Cloudflare
├── .dev.vars                    # Vars locales (NO commitear — en .gitignore)
├── .gitignore
├── build/                       # Output de worker-build (gitignored)
│   └── worker/
│       └── shim.mjs             # Glue JS generado automáticamente
├── src/
│   ├── lib.rs                   # Entry point: #[event(fetch)] + Router
│   ├── handler.rs               # Handlers HTTP: bootstrap, get_state, ws_upgrade
│   ├── durable.rs               # struct NowState + impl DurableObject
│   ├── protocol.rs              # Tipos de mensajes (serde structs)
│   └── utils.rs                 # is_valid_uuid(), validate_text() + unit tests
└── tests/
    └── integration.rs           # Tests de integración (requieren wasm runtime)
```

**`.gitignore` del backend:**
```gitignore
/target
/build
.dev.vars
*.wasm
.wrangler/
```

---

## 6. Esqueleto de código Rust/WASM

### `Cargo.toml`

```toml
[package]
name    = "now-api"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
worker       = { version = "0.4", features = ["http"] }
serde        = { version = "1",   features = ["derive"] }
serde_json   = "1"

[dev-dependencies]
wasm-bindgen-test = "0.3"

[profile.release]
opt-level = "z"   # Minimizar tamaño WASM
lto       = true
```

---

### `src/protocol.rs`

```rust
use serde::{Deserialize, Serialize};

// ── Cliente → Servidor ─────────────────────────────────────────────

#[derive(Deserialize, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ClientMessage {
    Update { text: String },
    Ping,
}

// ── Servidor → Cliente ─────────────────────────────────────────────

#[derive(Serialize, Debug, Clone)]
pub struct UserStateDto {
    pub user_id: String,
    pub text:    String,
    pub ts:      u64,
}

#[derive(Serialize, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ServerMessage {
    Snapshot   { states: Vec<UserStateDto> },
    StateUpdate(UserStateDto),
    Pong,
    Error      { code: u16, msg: String },
}

// ── Estado persistido en DO storage ───────────────────────────────

#[derive(Serialize, Deserialize, Clone, Default)]
pub struct UserState {
    pub text: String,  // max 140 chars
    pub ts:   u64,     // Unix ms
}
```

---

### `src/utils.rs`

```rust
/// Valida UUID v4 (formato xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx).
pub fn is_valid_uuid(s: &str) -> bool {
    let parts: Vec<&str> = s.split('-').collect();
    if parts.len() != 5 { return false; }
    if parts[0].len() != 8  { return false; }
    if parts[1].len() != 4  { return false; }
    if parts[2].len() != 4  { return false; }
    if parts[3].len() != 4  { return false; }
    if parts[4].len() != 12 { return false; }
    // Verificar versión 4 y variante
    let version = parts[2].chars().nth(0).unwrap_or('0');
    let variant = parts[3].chars().nth(0).unwrap_or('0');
    if version != '4' { return false; }
    if !"89ab".contains(variant) { return false; }
    s.chars().all(|c| c.is_ascii_hexdigit() || c == '-')
}

/// Valida texto de estado: no vacío (post-trim), máx 140 chars UTF-8.
pub fn validate_text(text: &str) -> Result<&str, &'static str> {
    let trimmed = text.trim();
    if trimmed.is_empty()              { return Err("text is empty"); }
    if trimmed.chars().count() > 140   { return Err("text exceeds 140 characters"); }
    Ok(trimmed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn valid_uuid_v4() {
        assert!(is_valid_uuid("550e8400-e29b-41d4-a716-446655440000"));
        assert!(is_valid_uuid("00000000-0000-4000-a000-000000000000"));
    }

    #[test]
    fn invalid_uuid() {
        assert!(!is_valid_uuid("not-a-uuid"));
        assert!(!is_valid_uuid("550e8400-e29b-11d4-a716-446655440000")); // version 1, not 4
        assert!(!is_valid_uuid(""));
    }

    #[test]
    fn validate_text_ok() {
        assert_eq!(validate_text("hola mundo").unwrap(), "hola mundo");
        assert_eq!(validate_text("  trim me  ").unwrap(), "trim me");
    }

    #[test]
    fn validate_text_empty() {
        assert!(validate_text("").is_err());
        assert!(validate_text("   ").is_err());
    }

    #[test]
    fn validate_text_too_long() {
        let long = "a".repeat(141);
        assert!(validate_text(&long).is_err());
    }

    #[test]
    fn validate_text_exactly_140() {
        let ok = "a".repeat(140);
        assert!(validate_text(&ok).is_ok());
    }
}
```

---

### `src/durable.rs`

```rust
use std::collections::HashMap;
use worker::*;
use crate::protocol::{ClientMessage, ServerMessage, UserState, UserStateDto};
use crate::utils::{is_valid_uuid, validate_text};

/// Key en DO persistent storage.
const STORAGE_KEY: &str = "users";

#[durable_object]
pub struct NowState {
    state:  State,
    env:    Env,
    users:  HashMap<String, UserState>,
    loaded: bool,
}

#[durable_object]
impl DurableObject for NowState {
    fn new(state: State, env: Env) -> Self {
        Self { state, env, users: HashMap::new(), loaded: false }
    }

    async fn fetch(&mut self, req: Request) -> Result<Response> {
        self.ensure_loaded().await?;
        let url  = req.url()?;
        let path = url.path();
        match path {
            p if p.ends_with("/bootstrap")    => self.handle_bootstrap().await,
            p if p.contains("/do/state/")     => {
                let uid = p.rsplit('/').next().unwrap_or("");
                self.handle_get_state(uid).await
            }
            p if p.ends_with("/ws")           => self.handle_ws_upgrade(req).await,
            _                                 => Response::error("Not Found", 404),
        }
    }

    /// Hibernation API — llamado por CF cuando llega un mensaje WS.
    async fn websocket_message(
        &mut self,
        ws: WebSocket,
        message: WebSocketIncomingMessage,
    ) -> Result<()> {
        self.ensure_loaded().await?;

        let text = match message {
            WebSocketIncomingMessage::String(s) => s,
            WebSocketIncomingMessage::Binary(_) => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4004, msg: "binary not supported".into(),
                });
                return Ok(());
            }
        };

        let msg: ClientMessage = match serde_json::from_str(&text) {
            Ok(m)  => m,
            Err(_) => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4004, msg: "invalid json".into(),
                });
                return Ok(());
            }
        };

        match msg {
            ClientMessage::Ping             => { let _ = ws.send(&ServerMessage::Pong); }
            ClientMessage::Update { text }  => self.handle_update(&ws, text).await?,
        }
        Ok(())
    }

    /// Hibernation API — llamado al cerrar conexión WS.
    async fn websocket_close(
        &mut self,
        _ws: WebSocket,
        _code: usize,
        _reason: String,
        _was_clean: bool,
    ) -> Result<()> {
        // Con Hibernation API el runtime limpia la conexión automáticamente.
        // Aquí podríamos marcar al usuario como "offline" si se desea.
        Ok(())
    }
}

// ── Métodos internos ───────────────────────────────────────────────────

impl NowState {
    /// Carga estado desde persistent storage (solo una vez por ciclo de vida).
    async fn ensure_loaded(&mut self) -> Result<()> {
        if !self.loaded {
            self.users = self.state.storage()
                .get::<HashMap<String, UserState>>(STORAGE_KEY)
                .await
                .unwrap_or_default()
                .unwrap_or_default();
            self.loaded = true;
        }
        Ok(())
    }

    /// Persiste el mapa de usuarios en DO storage.
    async fn persist(&self) -> Result<()> {
        self.state.storage().put(STORAGE_KEY, &self.users).await
    }

    async fn handle_bootstrap(&self) -> Result<Response> {
        Response::from_json(&serde_json::json!({
            "version": "1.0.0",
            "ws_url":  "wss://now-api.workers.dev/ws",
            "states":  self.users_as_dto_list()
        }))
    }

    async fn handle_get_state(&self, user_id: &str) -> Result<Response> {
        match self.users.get(user_id) {
            Some(u) => Response::from_json(&UserStateDto {
                user_id: user_id.to_string(),
                text: u.text.clone(),
                ts: u.ts,
            }),
            None => Response::error(r#"{"error":"user_not_found"}"#, 404),
        }
    }

    /// Acepta upgrade WS, registra con Hibernation API, envía snapshot inicial.
    async fn handle_ws_upgrade(&mut self, req: Request) -> Result<Response> {
        let client_id = req.headers()
            .get("X-Client-Id")?
            .unwrap_or_default();

        // Validar UUID (ya validado en Worker, pero defensivo)
        if !is_valid_uuid(&client_id) {
            return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
        }

        let pair   = WebSocketPair::new()?;
        let server = pair.server;
        let client = pair.client;

        // Registrar con Hibernation API. Tag = client_id para identificar en mensajes.
        self.state.accept_web_socket_with_tags(&server, vec![client_id]);

        // Enviar snapshot del estado actual al nuevo cliente
        let snapshot = ServerMessage::Snapshot { states: self.users_as_dto_list() };
        server.send(&snapshot)?;

        Response::from_websocket(client)
    }

    /// Valida, actualiza estado, persiste y hace broadcast a todos.
    async fn handle_update(&mut self, ws: &WebSocket, text: String) -> Result<()> {
        // Identificar cliente via tag de la Hibernation API
        let client_id = match ws.get_tags().into_iter().next() {
            Some(id) => id,
            None     => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4002, msg: "client not identified".into(),
                });
                return Ok(());
            }
        };

        // Validar y limpiar texto
        let clean = match validate_text(&text) {
            Ok(t)  => t.to_string(),
            Err(e) => {
                let _ = ws.send(&ServerMessage::Error { code: 4001, msg: e.into() });
                return Ok(());
            }
        };

        // Timestamp en milisegundos (API del runtime CF Workers)
        let ts = worker::Date::now().as_millis();

        // Actualizar cache en memoria (atómico — DO single-threaded)
        self.users.insert(client_id.clone(), UserState { text: clean.clone(), ts });

        // Persistir en DO storage
        self.persist().await?;

        // Broadcast a TODAS las conexiones activas
        let update_json = serde_json::to_string(&ServerMessage::StateUpdate(UserStateDto {
            user_id: client_id,
            text: clean,
            ts,
        }))?;

        for active_ws in self.state.get_web_sockets() {
            let _ = active_ws.send_with_str(&update_json);
        }

        Ok(())
    }

    fn users_as_dto_list(&self) -> Vec<UserStateDto> {
        self.users.iter().map(|(id, u)| UserStateDto {
            user_id: id.clone(),
            text:    u.text.clone(),
            ts:      u.ts,
        }).collect()
    }
}
```

---

### `src/handler.rs`

```rust
use worker::*;
use crate::utils::is_valid_uuid;

const DO_BINDING:       &str = "NOW_DO";    // debe coincidir con wrangler.toml
const DO_INSTANCE_NAME: &str = "global";    // ID fijo de la instancia global

fn get_do_stub(env: &Env) -> Result<Stub> {
    env.durable_object(DO_BINDING)?
        .id_from_name(DO_INSTANCE_NAME)?
        .get_stub()
}

fn check_client_id(req: &Request) -> Result<String> {
    let id = req.headers()
        .get("X-Client-Id")?
        .ok_or_else(|| Error::RustError("missing X-Client-Id".into()))?;
    if !is_valid_uuid(&id) {
        return Err(Error::RustError("invalid X-Client-Id".into()));
    }
    Ok(id)
}

pub async fn handle_bootstrap(_req: Request, ctx: RouteContext<()>) -> Result<Response> {
    if check_client_id(&_req).is_err() {
        return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
    }
    let stub   = get_do_stub(&ctx.env)?;
    let do_req = Request::new_with_init(
        "http://do/bootstrap",
        RequestInit::new().with_headers(_req.headers().clone()),
    )?;
    stub.fetch_with_request(do_req).await
}

pub async fn handle_get_state(req: Request, ctx: RouteContext<()>) -> Result<Response> {
    if check_client_id(&req).is_err() {
        return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
    }
    let user_id = ctx.param("user_id").unwrap_or_default();
    if !is_valid_uuid(user_id) {
        return Response::error(r#"{"error":"invalid_user_id"}"#, 400);
    }
    let stub   = get_do_stub(&ctx.env)?;
    let do_req = Request::new_with_init(
        &format!("http://do/do/state/{user_id}"),
        RequestInit::new().with_headers(req.headers().clone()),
    )?;
    stub.fetch_with_request(do_req).await
}

pub async fn handle_ws(req: Request, ctx: RouteContext<()>) -> Result<Response> {
    if check_client_id(&req).is_err() {
        return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
    }
    let upgrade = req.headers().get("Upgrade")?.unwrap_or_default();
    if upgrade.to_lowercase() != "websocket" {
        return Response::error("Expected WebSocket upgrade", 426);
    }
    get_do_stub(&ctx.env)?.fetch_with_request(req).await
}
```

---

### `src/lib.rs`

```rust
use worker::*;

mod durable;
mod handler;
mod protocol;
mod utils;

pub use durable::NowState;  // Re-export: CF runtime necesita encontrar la clase DO

#[event(fetch)]
async fn fetch(req: Request, env: Env, _ctx: Context) -> Result<Response> {
    // Preflight CORS
    if req.method() == Method::Options {
        let mut r = Response::empty()?;
        r.headers_mut().set("Access-Control-Allow-Origin",  "*")?;
        r.headers_mut().set("Access-Control-Allow-Methods", "GET, OPTIONS")?;
        r.headers_mut().set("Access-Control-Allow-Headers", "X-Client-Id")?;
        return Ok(r);
    }

    let resp = Router::new()
        .get_async("/bootstrap",       handler::handle_bootstrap)
        .get_async("/state/:user_id",  handler::handle_get_state)
        .get_async("/ws",              handler::handle_ws)
        .run(req, env)
        .await?;

    // Añadir CORS a todas las respuestas
    let mut r = resp;
    r.headers_mut().set("Access-Control-Allow-Origin", "*")?;
    Ok(r)
}
```

---

## 7. Wrangler configuration

### `wrangler.toml`

```toml
name               = "now-api"
main               = "build/worker/shim.mjs"
compatibility_date = "2024-09-23"

# Reemplazar con tu Account ID (wrangler whoami)
account_id = "TU_ACCOUNT_ID_AQUI"

[build]
command = "cargo install -q worker-build && worker-build --release"

# ── Durable Objects ──────────────────────────────────────────────────
[[durable_objects.bindings]]
name       = "NOW_DO"      # Nombre del binding en código Rust
class_name = "NowState"    # Nombre exacto del struct #[durable_object]

# Migration obligatoria: registra la clase en CF (solo primera vez)
[[migrations]]
tag         = "v1"
new_classes = ["NowState"]

# ── Variables de entorno ─────────────────────────────────────────────
[vars]
ENVIRONMENT = "production"

# ── Custom domain (opcional) ─────────────────────────────────────────
# routes = [{ pattern = "api.tudominio.com/*", zone_name = "tudominio.com" }]
```

### `.dev.vars` (solo local — NO commitear)

```ini
ENVIRONMENT=development
```

### Comandos de referencia

| Acción | Comando |
|--------|---------|
| Instalar wrangler | `npm install -g wrangler@3` |
| Login en Cloudflare | `wrangler login` |
| Ver account_id | `wrangler whoami` |
| Desarrollo local | `wrangler dev` → `http://localhost:8787` |
| Deploy a producción | `wrangler deploy` |
| Ver logs en vivo | `wrangler tail` |
| Listar deployments | `wrangler deployments list` |

### Primer deploy (orden exacto)

```bash
cd backend

# 1. Autenticarse
wrangler login

# 2. Obtener y pegar account_id en wrangler.toml
wrangler whoami

# 3. Build local (verifica compilación Rust → WASM)
wrangler dev

# 4. Probar localmente
curl -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000" \
     http://localhost:8787/bootstrap

wscat -c "ws://localhost:8787/ws" \
      -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000"

# 5. Deploy a producción (aplica migration v1 automáticamente)
wrangler deploy
# Output: https://now-api.<subdomain>.workers.dev

# 6. Verificar en producción
curl -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000" \
     https://now-api.<subdomain>.workers.dev/bootstrap
```

---

## 8. Estructura del proyecto Android

```
android-app/
├── settings.gradle.kts
├── build.gradle.kts              # Root: classpath plugins
├── gradle/
│   └── libs.versions.toml        # Version catalog centralizado
└── app/
    ├── build.gradle.kts          # App: compileSdk, minSdk, Hilt, BuildConfig
    ├── proguard-rules.pro
    └── src/
        └── main/
            ├── AndroidManifest.xml
            └── java/com/now/app/
                ├── NowApplication.kt              # @HiltAndroidApp
                ├── MainActivity.kt               # Single Activity
                ├── di/
                │   └── AppModule.kt              # @Provides: OkHttp, Retrofit, etc.
                ├── data/
                │   ├── model/
                │   │   ├── ApiModels.kt          # BootstrapResponse, UserStatusDto
                │   │   └── WsMessages.kt         # Sealed class ServerMessage
                │   ├── local/
                │   │   └── ClientIdManager.kt    # UUID en EncryptedSharedPrefs
                │   ├── remote/
                │   │   ├── NowApiService.kt      # Retrofit interface
                │   │   └── NowWsClient.kt        # OkHttp WebSocket
                │   └── NowRepository.kt          # Backoff + flow de estados
                └── ui/
                    ├── NowViewModel.kt           # StateFlow + reconexión
                    ├── NowScreen.kt              # Compose UI
                    └── theme/
                        └── Theme.kt             # Material3 mínimo
```

**Único permiso en AndroidManifest.xml:**
```xml
<uses-permission android:name="android.permission.INTERNET" />
```

---

## 9. Esqueleto de código Android

### `ClientIdManager.kt`

```kotlin
package com.now.app.data.local

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

// Decisión: UUID v4 persistente.
// Justificación: 122 bits de entropía → imposible colisión; no requiere infraestructura de auth.
// Almacenado en EncryptedSharedPreferences (AES256-SIV keys, AES256-GCM values via Android Keystore).

@Singleton
class ClientIdManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "now_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun getOrCreate(): String =
        prefs.getString(KEY, null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY, it).apply() }

    companion object { private const val KEY = "client_id" }
}
```

---

### `WsMessages.kt`

```kotlin
package com.now.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UserStatusDto(
    @SerialName("user_id") val userId: String,
    val text: String,
    val ts: Long,
)

@Serializable
sealed class ServerMessage {
    @Serializable @SerialName("snapshot")
    data class Snapshot(val states: List<UserStatusDto>) : ServerMessage()

    @Serializable @SerialName("state_update")
    data class StateUpdate(
        @SerialName("user_id") val userId: String,
        val text: String,
        val ts: Long,
    ) : ServerMessage()

    @Serializable @SerialName("pong")
    data object Pong : ServerMessage()

    @Serializable @SerialName("error")
    data class Error(val code: Int, val msg: String) : ServerMessage()
}

// ── Mensajes Cliente → Servidor ──────────────────────────────────────

@Serializable
data class UpdateMessage(val type: String = "update", val text: String)

@Serializable
data class PingMessage(val type: String = "ping")
```

---

### `NowWsClient.kt`

```kotlin
package com.now.app.data.remote

import com.now.app.BuildConfig
import com.now.app.data.local.ClientIdManager
import com.now.app.data.model.ServerMessage
import com.now.app.data.model.UpdateMessage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NowWsClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val clientIdManager: ClientIdManager,
) {
    private var activeSocket: WebSocket? = null
    private val json = Json { ignoreUnknownKeys = true }

    /** Abre conexión WS y emite ServerMessage. El Flow falla al perder conexión. */
    fun connect(): Flow<ServerMessage> = callbackFlow {
        val request = Request.Builder()
            .url("${BuildConfig.WS_BASE_URL}/ws")
            .addHeader("X-Client-Id", clientIdManager.getOrCreate())
            .build()

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { json.decodeFromString(ServerMessage.serializer(), text) }
                    .onSuccess { trySend(it) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }
        })
        activeSocket = ws
        awaitClose { ws.close(1000, "client_closing"); activeSocket = null }
    }

    /** Envía update de estado. No-op si no hay conexión activa. */
    fun sendUpdate(text: String) {
        val msg = Json.encodeToString(UpdateMessage.serializer(), UpdateMessage(text = text))
        activeSocket?.send(msg)
    }
}
```

---

### `NowRepository.kt`

```kotlin
package com.now.app.data

import com.now.app.data.local.ClientIdManager
import com.now.app.data.model.ServerMessage
import com.now.app.data.model.UserStatusDto
import com.now.app.data.remote.NowApiService
import com.now.app.data.remote.NowWsClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.random.Random

@Singleton
class NowRepository @Inject constructor(
    private val wsClient: NowWsClient,
    private val apiService: NowApiService,
    private val clientIdManager: ClientIdManager,
) {
    private val _states = MutableStateFlow<List<UserStatusDto>>(emptyList())
    val states = _states.asStateFlow()

    /** Flow infinito: mantiene conexión WS con backoff exponencial.
     *  Debe colectarse en viewModelScope. Nunca lanza excepciones. */
    val connectionFlow: Flow<Unit> = flow {
        var retryDelay = INITIAL_RETRY_MS
        while (true) {
            try {
                // Bootstrap REST antes de abrir WS (estado fresco en reconexión)
                runCatching {
                    val bootstrap = apiService.bootstrap(clientIdManager.getOrCreate())
                    _states.value = bootstrap.states
                }
                // Colectar mensajes WS hasta que falle la conexión
                wsClient.connect().collect { msg ->
                    retryDelay = INITIAL_RETRY_MS  // reset al recibir mensajes OK
                    when (msg) {
                        is ServerMessage.Snapshot    -> _states.value = msg.states
                        is ServerMessage.StateUpdate -> _states.update { list ->
                            val idx = list.indexOfFirst { it.userId == msg.userId }
                            val dto = UserStatusDto(msg.userId, msg.text, msg.ts)
                            if (idx >= 0) list.toMutableList().also { it[idx] = dto }
                            else list + dto
                        }
                        is ServerMessage.Pong  -> Unit
                        is ServerMessage.Error -> Unit
                    }
                }
            } catch (_: Exception) {
                val jitter = Random.nextLong(0L, retryDelay / 2)
                delay(retryDelay + jitter)
                retryDelay = min(retryDelay * 2, MAX_RETRY_MS)
            }
        }
    }

    fun sendUpdate(text: String) = wsClient.sendUpdate(text)

    companion object {
        private const val INITIAL_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS     = 30_000L
    }
}
```

---

### `NowViewModel.kt`

```kotlin
package com.now.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.now.app.data.NowRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NowViewModel @Inject constructor(
    private val repository: NowRepository,
) : ViewModel() {

    /** Lista en tiempo real de todos los estados de usuarios. */
    val states = repository.states.stateIn(
        scope   = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )

    init {
        // Iniciar y mantener la conexión WS mientras el ViewModel vive.
        viewModelScope.launch { repository.connectionFlow.collect {} }
    }

    fun updateStatus(text: String) {
        if (text.isBlank() || text.trim().length > 140) return
        repository.sendUpdate(text.trim())
    }
}
```

---

### `NowScreen.kt`

```kotlin
package com.now.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

@Composable
fun NowScreen(vm: NowViewModel = hiltViewModel()) {
    val states by vm.states.collectAsState()
    var input  by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        OutlinedTextField(
            value         = input,
            onValueChange = { if (it.length <= 140) input = it },
            label         = { Text("¿Qué estás haciendo ahora?") },
            modifier      = Modifier.fillMaxWidth(),
            maxLines      = 2,
            trailingIcon  = {
                TextButton(
                    onClick  = { vm.updateStatus(input); input = "" },
                    enabled  = input.isNotBlank(),
                ) { Text("OK") }
            },
        )
        Spacer(Modifier.height(16.dp))
        LazyColumn {
            items(states, key = { it.userId }) { s ->
                ListItem(
                    headlineContent   = { Text(s.text) },
                    supportingContent = { Text("...${s.userId.takeLast(8)}") },
                )
                HorizontalDivider()
            }
        }
    }
}
```

---

## 10. Tests mínimos

### Backend — Unit tests (sin WASM runtime)

```bash
cd backend
cargo test
```

Los tests en `src/utils.rs` cubren:
- Validación UUID v4 (válido, inválido, versión incorrecta)
- Validación de texto (ok, vacío, demasiado largo, exactamente 140)

Salida esperada:
```
running 6 tests
test utils::tests::valid_uuid_v4 ... ok
test utils::tests::invalid_uuid ... ok
test utils::tests::validate_text_ok ... ok
test utils::tests::validate_text_empty ... ok
test utils::tests::validate_text_too_long ... ok
test utils::tests::validate_text_exactly_140 ... ok
test result: ok. 6 passed
```

### Backend — Tests de integración con wrangler dev

```bash
# Terminal 1
cd backend && wrangler dev --local

# Terminal 2 — Bootstrap
curl -s \
  -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000" \
  http://localhost:8787/bootstrap | jq .

# Terminal 2 — WebSocket (abrir dos terminales con distintos UUIDs)
wscat -c "ws://localhost:8787/ws" \
      -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000"
# Enviar: {"type":"update","text":"hola desde wscat"}
# Recibir en ambas conexiones: {"type":"state_update",...}

# Test de rehidratación: matar wrangler dev, relanzar, bootstrap de nuevo
# El estado debe persistir en .wrangler/state/
```

### Test de concurrencia (bash)

```bash
# Simular dos usuarios actualizando al mismo tiempo
UUID1="00000000-0000-4000-8000-000000000001"
UUID2="00000000-0000-4000-8000-000000000002"

wscat -c "ws://localhost:8787/ws" -H "X-Client-Id: $UUID1" &
wscat -c "ws://localhost:8787/ws" -H "X-Client-Id: $UUID2" &
# Enviar updates desde ambas conexiones y verificar que el broadcast llega a las dos.
```

### Android — Unit tests

```bash
cd android-app
./gradlew test
```

Test de referencia para `ClientIdManager`:

```kotlin
// app/src/test/java/com/now/app/ClientIdManagerTest.kt
@Test fun `generates valid UUID v4 on first call`() {
    val id = clientIdManager.getOrCreate()
    assertThat(id).matches(
        "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
    )
}

@Test fun `returns same UUID on subsequent calls`() {
    val id1 = clientIdManager.getOrCreate()
    val id2 = clientIdManager.getOrCreate()
    assertThat(id1).isEqualTo(id2)
}
```

---

## 11. Despliegue y pruebas locales

### Pre-requisitos

```bash
# Rust + target WASM
rustup target add wasm32-unknown-unknown
rustup update stable

# Node.js 18+ (para wrangler)
node --version  # >= 18.0.0

# Herramientas
npm install -g wrangler@3
npm install -g wscat

# worker-build (compilador Rust → WASM para CF)
cargo install worker-build
```

### Deploy a Cloudflare (pasos exactos)

```bash
cd backend

# 1. Autenticarse (abre browser)
wrangler login

# 2. Obtener Account ID
wrangler whoami
# → Account: Tu Nombre (ID: abcdef1234567890)
# Copiar ID → wrangler.toml: account_id = "abcdef1234567890"

# 3. Probar localmente (hot-reload)
wrangler dev
# Disponible en: http://localhost:8787
# DO state persiste en: .wrangler/state/v3/

# 4. Test local completo
curl -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000" \
     http://localhost:8787/bootstrap

# 5. Deploy producción (aplica migration "v1" la primera vez)
wrangler deploy
# → Published now-api (https://now-api.<subdomain>.workers.dev)
# Guardar esta URL para el BuildConfig de Android

# 6. Verificar en producción
curl -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000" \
     https://now-api.<subdomain>.workers.dev/bootstrap

wscat -c "wss://now-api.<subdomain>.workers.dev/ws" \
      -H "X-Client-Id: 550e8400-e29b-41d4-a716-446655440000"
```

### Probar desde dispositivo Android

**Producción** (recomendado): `wrangler deploy` expone una URL pública `*.workers.dev` inmediatamente. No se necesita ngrok.

```kotlin
// app/build.gradle.kts
buildTypes {
    release {
        buildConfigField("String", "BASE_URL",    "\"https://now-api.<subdomain>.workers.dev\"")
        buildConfigField("String", "WS_BASE_URL", "\"wss://now-api.<subdomain>.workers.dev\"")
    }
    debug {
        // Opción A: Usar URL de producción también en debug (más simple)
        buildConfigField("String", "BASE_URL",    "\"https://now-api.<subdomain>.workers.dev\"")
        buildConfigField("String", "WS_BASE_URL", "\"wss://now-api.<subdomain>.workers.dev\"")

        // Opción B: IP local para desarrollo (dispositivo físico en misma red)
        // buildConfigField("String", "BASE_URL",    "\"http://192.168.1.X:8787\"")
        // buildConfigField("String", "WS_BASE_URL", "\"ws://192.168.1.X:8787\"")
        // + AndroidManifest debug: android:usesCleartextTraffic="true"
    }
}
```

---

## 12. Valores de configuración y secretos

### Tabla completa de variables

| Variable | Valor ejemplo | Dónde guardar |
|----------|--------------|---------------|
| `CF_ACCOUNT_ID` | `abcdef1234567890abcdef` | `wrangler.toml` (no es secreto) + GitHub Actions secret |
| `CLOUDFLARE_API_TOKEN` | `abc...xyz` | GitHub Actions secret **solamente** (nunca en código) |
| `NOW_DO_BINDING` | `NOW_DO` | Hardcodeado en Rust: `env.durable_object("NOW_DO")` |
| `NOW_DO_CLASS` | `NowState` | Hardcodeado en `wrangler.toml`: `class_name = "NowState"` |
| `BASE_URL` (Android) | `https://now-api.<sub>.workers.dev` | `app/build.gradle.kts` |
| `WS_BASE_URL` (Android) | `wss://now-api.<sub>.workers.dev` | `app/build.gradle.kts` |
| `KEYSTORE_PASSWORD` | generado con keytool | GitHub Actions secret |
| `KEY_PASSWORD` | generado con keytool | GitHub Actions secret |

### Crear Cloudflare API Token

1. Ir a: `dash.cloudflare.com` → My Profile → API Tokens
2. Create Token → usar template **"Edit Cloudflare Workers"**
3. Copiar el token generado
4. GitHub repo → Settings → Secrets and variables → Actions → `New repository secret`
   - Name: `CLOUDFLARE_API_TOKEN`, Value: el token

### Secretos de runtime en wrangler

```bash
# Si en el futuro necesitas secretos en el Worker (ej: rate-limit key)
wrangler secret put MY_SECRET_KEY
# Prompt: Enter value: (no aparece en pantalla)

# Listar secretos configurados
wrangler secret list
```

### `github/workflows/deploy.yml`

```yaml
name: Deploy Backend

on:
  push:
    branches: [main]
    paths: ['backend/**']

jobs:
  deploy:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions-rs/toolchain@v1
        with:
          toolchain: stable
          target: wasm32-unknown-unknown
          override: true
      - run: npm install -g wrangler@3
      - run: cargo install worker-build
        working-directory: backend
      - run: wrangler deploy
        working-directory: backend
        env:
          CLOUDFLARE_API_TOKEN: ${{ secrets.CLOUDFLARE_API_TOKEN }}
          CF_ACCOUNT_ID:        ${{ secrets.CF_ACCOUNT_ID }}
```

---

## 13. Riesgos, límites del free tier y plan de migración

### ⚠️ Riesgo crítico: Durable Objects requieren Workers Paid Plan

| Plan | Precio | Durable Objects |
|------|--------|----------------|
| Workers Free | $0/mes | ❌ **No disponible** |
| Workers Paid | **$5/mes** | ✅ Incluido (1M requests + 400K GB-s CPU + 1GB storage) |

**Coste real de Now a pequeña escala: ~$5/mes** (el mínimo del plan Paid). No existe forma de usar DOs en el free tier.

**Alternativa real $0:** Usar Cloudflare KV para persistencia + polling cada 5s en Android. Pierde tiempo real verdadero, pero funciona en free tier.

---

### Límites relevantes del plan Paid

| Recurso | Incluido ($5/mes) | Riesgo |
|---------|-------------------|--------|
| Worker requests | 10M/mes | OK hasta ~300K usuarios activos/día |
| DO requests | 1M/mes | Monitorear con `wrangler tail` |
| DO storage | 1 GB | OK: 10K usuarios ≈ 2 MB |
| DO CPU | 400K GB-s/mes | Bajo con Hibernation API (0 CPU en idle) |
| WS por DO | ~32,768 | **Cuello de botella real** |
| DO value size | 128 KB | ~640 usuarios en un solo put. Ver abajo. |

### Los 4 riesgos principales

| # | Riesgo | Umbral | Solución |
|---|--------|--------|----------|
| 1 | **128 KB limit en DO storage** | ~640 usuarios | Shard: `id_from_name("shard-" + (hash % 10))`. Cada shard = 640 usuarios. |
| 2 | **32K WS por DO** | ~32K usuarios simultáneos | Shard geográfico o por grupo. Worker hashea client_id → elige DO. |
| 3 | **Latencia geográfica** | Usuarios fuera de región CF del DO | `id_from_name(cf.continent)` para 5 shards regionales. |
| 4 | **Coste creciente** | >10M requests/mes | Plan Paid escala: $0.30/M requests + $0.20/M DO requests. |

### Plan de migración gradual

```
Fase 0 (0–1K usuarios): 1 DO global, 1 Worker. $5/mes.

Fase 1 (1K–25K usuarios): Shard por primer carácter UUID hex (16 shards).
  DO: id_from_name("shard-" + client_id[0])
  Storage por shard: ~50KB. Sin cambios en Android.

Fase 2 (25K–100K usuarios): Shard regional + Cloudflare D1 para historial opcional.
  Worker: usa cf.continent (NA, EU, AS, SA, AF) → 5 DOs.

Fase 3 (100K+ usuarios): Evaluar migración a arquitectura dedicada:
  - Backend: Railway / Fly.io con Redis Pub/Sub + PostgreSQL.
  - Mantener API compatible → cero cambios en Android.
```

---

## 14. Checklist Play Store

### Assets mínimos requeridos

| Asset | Especificación | Herramienta sugerida |
|-------|----------------|---------------------|
| App icon | 512×512 px, PNG, sin transparencia | Figma / Android Studio Image Asset |
| Adaptive icon | `res/mipmap-anydpi-v26/` (foreground + background) | Android Studio Image Asset Wizard |
| Feature graphic | 1024×500 px, JPG o PNG | Canva / Figma |
| Screenshots | Mín. 2 teléfono (1080×1920 px) | Emulador Android Studio |
| Short description | Max 80 chars | "Ve qué están haciendo todos, ahora mismo." |

### Privacy Policy (texto mínimo — publicar en GitHub Pages o Cloudflare Pages)

```
Privacy Policy — Now App
Last updated: 2026-02-13

Now App does not collect, store, or share any personally identifiable information.
Users are identified solely by an anonymous random ID generated on-device and stored
locally using Android's encrypted storage. Status updates are transmitted to our servers
only to display them in real time to other users and are not linked to any personal identity.
We do not use analytics, advertising SDKs, or tracking of any kind. No data is sold or
shared with third parties. The app requires only the INTERNET permission.

Contact: [tu-email@ejemplo.com]
```

### Firma y generación del AAB

```bash
# Generar keystore (una sola vez — guardar en lugar MUY seguro)
keytool -genkey -v \
  -keystore now-release-key.jks \
  -alias now-key-alias \
  -keyalg RSA -keysize 2048 \
  -validity 10000

# NUNCA commitear el .jks. Añadir a .gitignore.

# Configurar en app/build.gradle.kts:
signingConfigs {
    create("release") {
        storeFile     = file("../now-release-key.jks")
        storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
        keyAlias      = "now-key-alias"
        keyPassword   = System.getenv("KEY_PASSWORD") ?: ""
    }
}
buildTypes {
    release { signingConfig = signingConfigs.getByName("release") }
}

# Generar AAB firmado
./gradlew bundleRelease
# Output: app/build/outputs/bundle/release/app-release.aab
```

### Pasos para subir a Play Store (orden exacto)

```
1. play.google.com/console → Crear aplicación
   - Tipo: App, Idioma: Español (o inglés)
   - Categoría: Social / Comunicación
   - Precio: Gratis

2. Testing → Internal testing → Create new release
   - Subir: app-release.aab
   - Nombre de versión: 1.0.0 (1)

3. Store listing (ficha)
   - Título: "Now — Estado en tiempo real"
   - Short description: (max 80 chars)
   - Full description: (max 4000 chars)
   - Screenshots: mín. 2 teléfono
   - Feature graphic: 1024×500

4. Content rating → Completar cuestionario (responder todo "No")
   → Rating: Apto para todos

5. App access → "All features accessible without restrictions"

6. Privacy policy → Pegar URL de tu página (GitHub Pages, etc.)

7. Guardar → Enviar a revisión de Internal Testing
   (Internal Testing no requiere revisión de Google)

8. Añadir testers por email → Compartir enlace de opt-in

9. Cuando esté probado → Promover a Production
   → Revisión automática de Google: 3–7 días hábiles
```

### `AndroidManifest.xml` mínimo

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <!-- Único permiso requerido -->
    <uses-permission android:name="android.permission.INTERNET" />

    <application
        android:name=".NowApplication"
        android:allowBackup="false"
        android:icon="@mipmap/ic_launcher"
        android:label="Now"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:supportsRtl="true"
        android:theme="@style/Theme.Now">

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

    </application>
</manifest>
```

### `app/build.gradle.kts` — configuración Play Store

```kotlin
android {
    namespace    = "com.now.app"
    compileSdk   = 35

    defaultConfig {
        applicationId = "com.now.app"
        minSdk        = 26    // Android 8.0 = >92% de dispositivos activos
        targetSdk     = 35
        versionCode   = 1
        versionName   = "1.0.0"
    }

    buildFeatures {
        compose     = true
        buildConfig = true    // Requerido para BuildConfig.BASE_URL
    }
}
```

---

*Documento generado para el proyecto Now — stack Cloudflare Workers (Rust/WASM) + Durable Objects + Android (Kotlin/Compose). Versión 1.0.0 — 2026-02-13*
