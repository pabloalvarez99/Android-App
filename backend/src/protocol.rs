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
    Snapshot    { states: Vec<UserStateDto> },
    StateUpdate(UserStateDto),
    Pong,
    Error       { code: u16, msg: String },
}

// ── Estado persistido en DO storage ───────────────────────────────

/// Se serializa a JSON y se guarda en DO storage con clave "users".
/// Tamaño estimado: ~100-200 bytes por usuario.
#[derive(Serialize, Deserialize, Clone, Default)]
pub struct UserState {
    pub text: String,  // Frase del usuario, max 140 chars UTF-8
    pub ts:   u64,     // Unix timestamp en milisegundos
}
