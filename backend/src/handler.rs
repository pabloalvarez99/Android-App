use worker::*;
use crate::utils::is_valid_uuid;

const DO_BINDING:       &str = "NOW_DO";
const DO_INSTANCE_NAME: &str = "global";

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

pub async fn handle_bootstrap(req: Request, ctx: RouteContext<()>) -> Result<Response> {
    if check_client_id(&req).is_err() {
        return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
    }
    let stub   = get_do_stub(&ctx.env)?;
    let do_req = Request::new_with_init(
        "http://do/bootstrap",
        RequestInit::new().with_headers(req.headers().clone()),
    )?;
    stub.fetch_with_request(do_req).await
}

pub async fn handle_get_state(req: Request, ctx: RouteContext<()>) -> Result<Response> {
    if check_client_id(&req).is_err() {
        return Response::error(r#"{"error":"invalid_client_id"}"#, 400);
    }
    let user_id = ctx.param("user_id").map(|s| s.as_str()).unwrap_or("");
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
    // Forwarding preserva todos los headers (X-Client-Id, Upgrade, Connection)
    get_do_stub(&ctx.env)?.fetch_with_request(req).await
}
