use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use worker::*;

use crate::protocol::{ClientMessage, ServerMessage, UserState, UserStateDto};
use crate::utils::{is_valid_uuid, validate_text};

/// Clave en DO persistent storage para el mapa de usuarios.
const STORAGE_KEY: &str = "users";

/// Durable Object global de Now.
///
/// Binding en wrangler.toml: name = "NOW_DO", class_name = "NowState"
/// Instancia: env.durable_object("NOW_DO").id_from_name("global")
///
/// IMPORTANTE: En workers-rs 0.7 todos los métodos del DO son `&self`.
/// La mutación se hace con RefCell (single-threaded, no hay riesgo de panic).
#[durable_object]
pub struct NowState {
    state:  State,
    env:    Env,
    users:  RefCell<HashMap<String, UserState>>,  // Interior mutability
    loaded: Cell<bool>,
}

impl DurableObject for NowState {
    fn new(state: State, env: Env) -> Self {
        Self {
            state,
            env,
            users:  RefCell::new(HashMap::new()),
            loaded: Cell::new(false),
        }
    }

    /// Entry point HTTP. El Worker delega todas las requests aquí.
    async fn fetch(&self, req: Request) -> Result<Response> {
        self.ensure_loaded().await?;
        let path = req.path();
        match path.as_str() {
            p if p.ends_with("/bootstrap")  => self.handle_bootstrap().await,
            p if p.contains("/do/state/")   => {
                let uid = p.rsplit('/').next().unwrap_or("");
                self.handle_get_state(uid).await
            }
            p if p.ends_with("/ws")         => self.handle_ws_upgrade(req).await,
            _                               => Response::error("Not Found", 404),
        }
    }

    /// Hibernation API — CF invoca esto cuando llega un mensaje WS.
    /// El DO puede haber estado hibernado entre mensajes (0 CPU en idle).
    async fn websocket_message(
        &self,
        ws:      WebSocket,
        message: WebSocketIncomingMessage,
    ) -> Result<()> {
        self.ensure_loaded().await?;

        let text = match message {
            WebSocketIncomingMessage::String(s) => s,
            WebSocketIncomingMessage::Binary(_) => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4004,
                    msg:  "binary messages not supported".into(),
                });
                return Ok(());
            }
        };

        let msg: ClientMessage = match serde_json::from_str(&text) {
            Ok(m)  => m,
            Err(_) => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4004,
                    msg:  "invalid json".into(),
                });
                return Ok(());
            }
        };

        match msg {
            ClientMessage::Ping            => { let _ = ws.send(&ServerMessage::Pong); }
            ClientMessage::Update { text } => self.handle_update(&ws, text).await?,
        }
        Ok(())
    }

    /// Hibernation API — CF invoca esto al cerrarse una conexión WS.
    async fn websocket_close(
        &self,
        _ws:        WebSocket,
        _code:      usize,
        _reason:    String,
        _was_clean: bool,
    ) -> Result<()> {
        // El runtime CF limpia la conexión automáticamente con Hibernation API.
        Ok(())
    }
}

// ── Métodos privados ─────────────────────────────────────────────────

impl NowState {
    /// Carga el estado desde DO storage (solo una vez por ciclo de vida del DO).
    async fn ensure_loaded(&self) -> Result<()> {
        if !self.loaded.get() {
            let stored = self.state.storage()
                .get::<HashMap<String, UserState>>(STORAGE_KEY)
                .await
                .unwrap_or_default()
                .unwrap_or_default();
            *self.users.borrow_mut() = stored;
            self.loaded.set(true);
        }
        Ok(())
    }

    /// Persiste el HashMap en DO storage.
    async fn persist(&self) -> Result<()> {
        let users = self.users.borrow().clone();
        self.state.storage().put(STORAGE_KEY, &users).await
    }

    async fn handle_bootstrap(&self) -> Result<Response> {
        Response::from_json(&serde_json::json!({
            "version": "1.0.0",
            "ws_url":  "wss://now-api.workers.dev/ws",
            "states":  self.users_as_dto_list()
        }))
    }

    async fn handle_get_state(&self, user_id: &str) -> Result<Response> {
        match self.users.borrow().get(user_id).cloned() {
            Some(u) => Response::from_json(&UserStateDto {
                user_id: user_id.to_string(),
                text:    u.text,
                ts:      u.ts,
            }),
            None => Response::error(r#"{"error":"user_not_found"}"#, 404),
        }
    }

    /// Acepta upgrade WS, registra con Hibernation API, envía snapshot.
    async fn handle_ws_upgrade(&self, req: Request) -> Result<Response> {
        let client_id = req.headers()
            .get("X-Client-Id")?
            .unwrap_or_default();

        if !is_valid_uuid(&client_id) {
            return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
        }

        let pair   = WebSocketPair::new()?;
        let server = pair.server;
        let client = pair.client;

        // Registrar con Hibernation API.
        // Tag = client_id → recuperable en websocket_message() via state.get_tags(&ws)
        self.state.accept_websocket_with_tags(&server, &[client_id.as_str()]);

        // Enviar snapshot al nuevo cliente
        let snapshot = ServerMessage::Snapshot { states: self.users_as_dto_list() };
        server.send(&snapshot)?;

        Response::from_websocket(client)
    }

    /// Valida → actualiza → persiste → broadcast.
    async fn handle_update(&self, ws: &WebSocket, text: String) -> Result<()> {
        // Recuperar client_id del tag asociado a esta conexión (Hibernation API)
        let tags = self.state.get_tags(ws);
        let client_id = match tags.into_iter().next() {
            Some(id) => id,
            None => {
                let _ = ws.send(&ServerMessage::Error {
                    code: 4002,
                    msg:  "client not identified; reconnect".into(),
                });
                return Ok(());
            }
        };

        let clean = match validate_text(&text) {
            Ok(t)  => t.to_string(),
            Err(e) => {
                let _ = ws.send(&ServerMessage::Error { code: 4001, msg: e.into() });
                return Ok(());
            }
        };

        // Timestamp en ms (API del runtime CF Workers)
        let ts = Date::now().as_millis();

        // Actualizar cache en memoria
        self.users.borrow_mut().insert(client_id.clone(), UserState {
            text: clean.clone(),
            ts,
        });

        // Persistir
        self.persist().await?;

        // Broadcast a todas las conexiones activas
        let update_json = serde_json::to_string(&ServerMessage::StateUpdate(UserStateDto {
            user_id: client_id,
            text:    clean,
            ts,
        }))?;

        for active_ws in self.state.get_websockets() {
            let _ = active_ws.send_with_str(&update_json);
        }

        Ok(())
    }

    fn users_as_dto_list(&self) -> Vec<UserStateDto> {
        self.users.borrow().iter().map(|(id, u)| UserStateDto {
            user_id: id.clone(),
            text:    u.text.clone(),
            ts:      u.ts,
        }).collect()
    }
}
