use std::sync::Arc;
use tokio::sync::RwLock;
use tracing_subscriber::EnvFilter;

use stalkerhek_engine::api;
use stalkerhek_engine::filter;
use stalkerhek_engine::live_hls::LiveHlsState;
use stalkerhek_engine::AppState;

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()))
        .init();

    let data_dir = std::path::Path::new("data");
    let state = AppState {
        profiles: Arc::new(RwLock::new(Vec::new())),
        filters: Arc::new(RwLock::new(filter::FilterStore::new())),
        runners: Arc::new(RwLock::new(Vec::new())),
        live_hls: Arc::new(LiveHlsState::new()),
        data_dir: data_dir.to_path_buf(),
    };

    let _ = state.live_hls.ensure_server().await;
    let app = api::build_router(state);
    let bind_addr =
        std::env::var("STALKERHEK_BIND_ADDR").unwrap_or_else(|_| "127.0.0.1:9900".to_string());
    if let Ok(listener) = tokio::net::TcpListener::bind(&bind_addr).await {
        let _ = axum::serve(listener, app).await;
    }
}
