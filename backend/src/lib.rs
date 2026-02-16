use worker::*;

mod durable;
mod handler;
mod protocol;
mod utils;

// Re-export obligatorio: el runtime CF necesita encontrar la clase DO.
pub use durable::NowState;

#[event(fetch)]
async fn fetch(req: Request, env: Env, _ctx: Context) -> Result<Response> {
    if req.method() == Method::Options {
        let mut r = Response::empty()?;
        r.headers_mut().set("Access-Control-Allow-Origin",  "*")?;
        r.headers_mut().set("Access-Control-Allow-Methods", "GET, OPTIONS")?;
        r.headers_mut().set("Access-Control-Allow-Headers", "X-Client-Id, Upgrade, Connection")?;
        return Ok(r);
    }

    let resp = Router::new()
        .get_async("/bootstrap",      handler::handle_bootstrap)
        .get_async("/state/:user_id", handler::handle_get_state)
        .get_async("/ws",             handler::handle_ws)
        .run(req, env)
        .await?;

    let mut r = resp;
    let _ = r.headers_mut().set("Access-Control-Allow-Origin", "*");
    Ok(r)
}
