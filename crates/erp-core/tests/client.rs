#![cfg(feature = "native")]

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use erp_core::{ErrorKind, client::dispatch};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::task::JoinHandle;
use url::{Url, form_urlencoded};

struct Request {
    line: String,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

fn fields(bytes: &[u8]) -> HashMap<String, String> {
    form_urlencoded::parse(bytes).into_owned().collect()
}

const OK: &str = "200 OK";
const LOGIN: &str =
    "200 OK\r\nSet-Cookie: full_name=Example\r\nSet-Cookie: sid=abc; Path=/; HttpOnly";
const DESK: &[u8] = br#"frappe.boot = {"user":{"name":"tester"}}; frappe.csrf_token = "csrf1";"#;
type Reply = (&'static str, &'static [u8]);

/// Reply in order, using a separate connection per request. Capture the wire
/// format independently of reqwest, including bodies containing invalid UTF-8.
async fn server(replies: Vec<Reply>) -> (String, JoinHandle<Vec<Request>>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let site = format!("http://{}", listener.local_addr().unwrap());
    let task = tokio::spawn(async move {
        let mut requests = vec![];
        for (status, reply) in replies {
            let mut socket = BufReader::new(listener.accept().await.unwrap().0);
            let mut line = String::new();
            socket.read_line(&mut line).await.unwrap();
            let mut headers = HashMap::new();
            loop {
                let mut header = String::new();
                socket.read_line(&mut header).await.unwrap();
                if header == "\r\n" {
                    break;
                }
                let (key, val) = header.split_once(':').unwrap();
                headers.insert(key.to_ascii_lowercase(), val.trim().to_owned());
            }
            let len = headers
                .get("content-length")
                .map_or(0, |v| v.parse().unwrap());
            let mut body = vec![0; len];
            socket.read_exact(&mut body).await.unwrap();
            requests.push(Request {
                line,
                headers,
                body,
            });
            let head = format!(
                "HTTP/1.1 {status}\r\nConnection: close\r\nContent-Length: {}\r\n\r\n",
                reply.len()
            );
            socket.write_all(head.as_bytes()).await.unwrap();
            socket.write_all(reply).await.unwrap();
        }
        requests
    });
    (site, task)
}

#[tokio::test]
async fn otp_cookie_csrf_and_frappe_encodings() {
    let (site, log) = server(vec![
        (
            OK,
            br#"{"tmp_id":"temp","verification":{"prompt":"Check email"}}"#,
        ),
        (LOGIN, br#"{"message":"Logged In"}"#),
        (OK, DESK),
        (OK, br#"{"data":[1],"has_next_page":true}"#),
        (OK, br#"{"message":true}"#),
        (OK, br#"{"data":"updated"}"#),
        ("200 OK\r\nSet-Cookie: sid=xyz; HttpOnly", DESK),
        (OK, br#"{"data":"ok"}"#),
    ])
    .await;
    let prompt = dispatch(&json!({"op":"password","site":site,"usr":"test","pwd":"a&b"}))
        .await
        .unwrap();
    assert_eq!(
        prompt,
        json!({"data":{"otp":true,"tmp_id":"temp","message":"Check email"}})
    );
    let login = dispatch(&json!({"op":"otp","site":site,"tmp_id":"temp","otp":"001234"}))
        .await
        .unwrap();
    assert_eq!(login["data"]["user"], "tester");
    let session = &login["session"];
    let params = json!({"filters":[["status","=","Open"]],"doc":{"qty":4},"name":"a & b"});
    for (method, path) in [
        ("GET", "/api/v2/document/Item"),
        ("POST", "/api/method/example"),
        ("PUT", "/api/v2/document/Item/AB%2F1"),
    ] {
        let result = dispatch(&json!({"op":"request","site":site,"session":session,
            "method":method,"path":path,"params":params}))
        .await
        .unwrap();
        assert!(result.get("session").is_none());
        if method == "GET" {
            assert_eq!(result["data"], json!({"data":[1],"has_next_page":true}));
        }
    }
    let boot = dispatch(&json!({"op":"boot","site":site,"session":session}))
        .await
        .unwrap();
    assert_eq!(boot["data"], login["data"]);
    dispatch(
        &json!({"op":"request","site":site,"session":boot["session"],
        "method":"DELETE","path":"/api/v2/document/Item/AB%2F1"}),
    )
    .await
    .unwrap();
    let req = log.await.unwrap();
    assert!(req[0].line.starts_with("POST /api/method/login "));
    assert_eq!(fields(&req[0].body)["pwd"], "a&b");
    let otp = fields(&req[1].body);
    assert_eq!(otp["otp"], "001234");
    assert_eq!(otp["tmp_id"], "temp");
    assert!(!otp.contains_key("pwd"));
    assert!(req[2].line.starts_with("GET /desk "));
    for r in &req[2..7] {
        assert_eq!(r.headers["cookie"], "sid=abc");
    }
    let query = req[3]
        .line
        .split_whitespace()
        .nth(1)
        .unwrap()
        .split_once('?')
        .unwrap()
        .1;
    for map in [fields(query.as_bytes()), fields(&req[4].body)] {
        assert_eq!(map["filters"], params["filters"].to_string());
        assert_eq!(map["doc"], params["doc"].to_string());
        assert_eq!(map["name"], "a & b");
    }
    assert_eq!(
        serde_json::from_slice::<Value>(&req[5].body).unwrap(),
        params
    );
    for r in [&req[4], &req[5], &req[7]] {
        assert_eq!(r.headers["x-frappe-csrf-token"], "csrf1");
    }
    assert_eq!(req[7].headers["cookie"], "sid=xyz");
}

#[tokio::test]
async fn pkce_checks_callback_and_refreshes_before_use() {
    let (site, log) = server(vec![
        (
            OK,
            br#"{"access_token":"first","refresh_token":"refresh","expires_in":"30"}"#,
        ),
        ("200 OK\r\nSet-Cookie: sid=Guest", DESK),
        (
            OK,
            br#"{"access_token":"second","refresh_token":"rotated","expires_in":3600}"#,
        ),
        (OK, br#"{"message":"pong"}"#),
    ])
    .await;
    let start = dispatch(&json!({"op":"oauth_start","site":site,"client_id":"mobile"}))
        .await
        .unwrap();
    let url = Url::parse(start["data"]["url"].as_str().unwrap()).unwrap();
    assert_eq!(
        url.path(),
        "/api/method/frappe.integrations.oauth2.authorize"
    );
    let query = fields(url.query().unwrap().as_bytes());
    let redirect = "in.lumevo.erp://oauth/callback";
    assert_eq!(query["redirect_uri"], redirect);
    assert_eq!(query["code_challenge_method"], "S256");
    assert!(!query.contains_key("code_verifier"));
    let state = &query["state"];
    let callback = format!("{redirect}?state={state}&code=abc%2Bdef");
    let mut finish = json!({"op":"oauth_finish","site":site,"pending":start["data"]["pending"]});
    for bad in [
        callback.replace(state, "bad"),
        callback.replace("callback", "other"),
        format!("{callback}&state={state}"),
        format!("{callback}&error=denied"),
    ] {
        finish["callback"] = json!(bad);
        assert_eq!(
            dispatch(&finish).await.unwrap_err().kind,
            ErrorKind::AuthExpired
        );
    }
    finish["callback"] = json!(callback);
    let login = dispatch(&finish).await.unwrap();
    let result = dispatch(
        &json!({"op":"request","site":site,"session":login["session"],
        "method":"GET","path":"/api/method/ping"}),
    )
    .await
    .unwrap();
    assert_eq!(result["data"]["message"], "pong");
    assert_eq!(result["session"]["refresh_token"], "rotated");
    let req = log.await.unwrap();
    let token = fields(&req[0].body);
    assert_eq!(token["code"], "abc+def");
    assert_eq!(token["redirect_uri"], redirect);
    assert_eq!(
        URL_SAFE_NO_PAD.encode(Sha256::digest(token["code_verifier"].as_bytes())),
        query["code_challenge"]
    );
    assert_eq!(req[1].headers["authorization"], "Bearer first");
    assert_eq!(fields(&req[2].body)["refresh_token"], "refresh");
    assert_eq!(req[3].headers["authorization"], "Bearer second");
    assert!(req.iter().all(|r| !r.headers.contains_key("cookie")));
}

#[tokio::test]
async fn files_and_site_boundary() {
    let (site, log) = server(vec![
        (LOGIN, br#"{"message":"Logged In"}"#),
        (OK, DESK),
        (OK, br#"{"message":{"file_url":"/private/files/a.bin"}}"#),
        (OK, b"\xff\0\x01"),
        (
            "307 Temporary Redirect\r\nLocation: http://127.0.0.1:1/elsewhere",
            b"",
        ),
        (
            "401 Unauthorized",
            br#"{"exception":"AuthenticationError: reflected-password"}"#,
        ),
    ])
    .await;
    let password = json!({"op":"password","site":site,"usr":"test","pwd":"reflected-password"});
    let login = dispatch(&password).await.unwrap();
    let session = &login["session"];
    for path in [
        "//other.example",
        "https://other.example",
        "/api/../login",
        "/api/%2e%2e/login",
        "/files/..%2Flogin",
        "/api/\\other",
        "/private/files/a%0D%0A",
    ] {
        let input = json!({"op":"download","site":site,"session":session,"path":path});
        assert_eq!(
            dispatch(&input).await.unwrap_err().kind,
            ErrorKind::Validation
        );
    }
    let wrong_site = json!({"op":"boot","site":"http://127.0.0.1:1","session":session});
    assert_eq!(
        dispatch(&wrong_site).await.unwrap_err().kind,
        ErrorKind::AuthExpired
    );
    let upload = dispatch(
        &json!({"op":"upload","site":site,"session":session,"filename":"a.bin",
        "content":"/wAB","params":{"is_private":1}}),
    )
    .await
    .unwrap();
    let download = json!({"op":"download","site":site,"session":session,"path":upload["data"]["message"]["file_url"]});
    assert_eq!(dispatch(&download).await.unwrap(), json!({"data":"/wAB"}));
    assert_eq!(
        dispatch(&download).await.unwrap_err().kind,
        ErrorKind::Validation
    );
    let err = dispatch(&password).await.unwrap_err();
    assert!(!err.message.contains("reflected-password"));
    let req = log.await.unwrap();
    assert!(req[2].line.starts_with("POST /api/method/upload_file "));
    assert!(req[2].body.windows(3).any(|bytes| bytes == b"\xff\0\x01"));
    let form = String::from_utf8_lossy(&req[2].body);
    assert!(form.contains("filename=\"a.bin\"") && form.contains("name=\"is_private\""));
    assert_eq!(req[2].headers["x-frappe-csrf-token"], "csrf1");
    assert_eq!(req[3].headers["cookie"], "sid=abc");
}

#[tokio::test]
async fn v15_keeps_its_desk_at_app() {
    let moved = ("301 Moved Permanently\r\nLocation: /app", &b""[..]);
    let expired = ("301 Moved Permanently\r\nLocation: /login", &b""[..]);
    let (site, log) = server(vec![
        (LOGIN, br#"{"message":"Logged In"}"#),
        moved,
        (OK, DESK),
        ("404 Not Found", b""),
        (OK, DESK),
        moved,
        expired,
    ])
    .await;
    let login = dispatch(&json!({"op":"password","site":site,"usr":"test","pwd":"a"}))
        .await
        .unwrap();
    assert_eq!(login["data"]["user"], "tester");
    let boot = json!({"op":"boot","site":site,"session":login["session"]});
    assert_eq!(dispatch(&boot).await.unwrap()["data"], login["data"]);
    assert_eq!(
        dispatch(&boot).await.unwrap_err().kind,
        ErrorKind::AuthExpired
    );
    let req = log.await.unwrap();
    for (i, path) in [(1, "/desk"), (2, "/app"), (4, "/app"), (6, "/app")] {
        assert!(req[i].line.starts_with(&format!("GET {path} ")));
    }
}
