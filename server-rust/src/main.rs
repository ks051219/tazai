//! 独立运行入口：与 Android 内嵌 JNI 入口共用 lib 的同一套服务，保证同步。
//! 用法：tazai-server [port] [rootDir] [token]，或环境变量
//! TAZAI_PORT / TAZAI_ROOT / TAZAI_TOKEN。token 为空放行（本地调试）。
//! 默认端口 18080，数据目录 ./tazai-data（数据库 rootDir/tazai.db）。

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let port: u16 = args
        .get(1)
        .and_then(|s| s.parse().ok())
        .or_else(|| std::env::var("TAZAI_PORT").ok().and_then(|s| s.parse().ok()))
        .unwrap_or(18080);
    let root = args
        .get(2)
        .cloned()
        .or_else(|| std::env::var("TAZAI_ROOT").ok())
        .unwrap_or_else(|| "./tazai-data".to_string());
    let token = args
        .get(3)
        .cloned()
        .or_else(|| std::env::var("TAZAI_TOKEN").ok())
        .unwrap_or_default();
    if let Err(e) = tazai_server::serve_blocking(port, &root, &token) {
        eprintln!("tazai-server 启动失败: {e}");
        std::process::exit(1);
    }
}
