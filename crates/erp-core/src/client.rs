//! Native request boundary. The caller stores the opaque session encrypted and
//! supplies it on the next call. The shared HTTP pool never stores cookies.

use crate::auth::{self, Login, Session};
use crate::boot::{self, Boot};
use crate::{ApiError, ErrorKind, Result, error, route, value};
use base64::{Engine, engine::general_purpose::STANDARD};
use reqwest::{Client, Method, RequestBuilder, Response, header, multipart, redirect};
use serde_json::{Value, json};
use std::{sync::LazyLock, time::Duration};
use url::Url;

fn invalid(message: &str) -> ApiError {
    ApiError::new(ErrorKind::Validation, message)
}

pub(crate) fn field<'a>(input: &'a Value, key: &str) -> Result<&'a str> {
    input[key]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| invalid(&format!("Missing or invalid {key}.")))
}

pub(crate) fn http() -> Result<&'static Client> {
    static HTTP: LazyLock<Result<Client>> = LazyLock::new(|| {
        let tls_error =
            || ApiError::new(ErrorKind::Server, "Could not set up a secure connection.");
        let roots =
            rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        // The workspace selects ring for its Android builds. rustls 0.23.48
        // deprecated that provider because it lacks post-quantum key exchange.
        #[allow(deprecated)]
        let provider = rustls::crypto::ring::default_provider();
        let mut tls = rustls::ClientConfig::builder_with_provider(provider.into())
            .with_safe_default_protocol_versions()
            .map_err(|_| tls_error())?
            .with_root_certificates(roots)
            .with_no_client_auth();
        tls.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
        Client::builder()
            .tls_backend_preconfigured(tls)
            .redirect(redirect::Policy::none())
            .connect_timeout(Duration::from_secs(15))
            .timeout(Duration::from_secs(120))
            .build()
            .map_err(|_| tls_error())
    });
    HTTP.as_ref().map_err(Clone::clone)
}

// reqwest's Display and Debug representations can contain query strings.
fn transport(err: reqwest::Error) -> ApiError {
    if err.is_timeout() {
        ApiError::new(ErrorKind::Timeout, "The server took too long to respond.")
    } else if err.is_builder() {
        invalid("Could not prepare this request.")
    } else if err.is_connect() {
        ApiError::new(
            ErrorKind::Offline,
            "Could not connect to the ERP site. Check the address and your connection.",
        )
    } else {
        ApiError::new(
            ErrorKind::Timeout,
            "The connection closed before the response was complete.",
        )
    }
}

// Frappe authenticates with sid alone. Ignore display cookies and avoid
// accepting a guest cookie in place of an authenticated session.
fn sid(response: &Response) -> Option<String> {
    response
        .headers()
        .get_all(header::SET_COOKIE)
        .iter()
        .filter_map(|value| {
            let pair = value.to_str().ok()?.split(';').next()?;
            pair.trim().strip_prefix("sid=")
        })
        .next_back()
        .map(String::from)
}

async fn send(request: RequestBuilder, signing_in: bool) -> Result<(Vec<u8>, Option<String>)> {
    let mut response = request.send().await.map_err(transport)?;
    let status = response.status();
    if status.is_redirection() {
        // A /desk redirect to /login is the usual expired-session response.
        if response
            .headers()
            .get(header::LOCATION)
            .and_then(|h| h.to_str().ok())
            .is_some_and(|location| location.starts_with("/login"))
        {
            return Err(auth::expired());
        }
        return Err(invalid(
            "The site redirected this request. Check the site address.",
        ));
    }
    let sid = sid(&response);
    let mut body = Vec::new();
    // Enforce the limit on decompressed bytes, even without Content-Length.
    let limit = if status.is_success() {
        64 * 1024 * 1024
    } else {
        1024 * 1024
    };
    while let Some(chunk) = response.chunk().await.map_err(transport)? {
        if chunk.len() > limit - body.len() {
            return Err(ApiError::new(
                ErrorKind::Server,
                "The response is too large to open on this device.",
            ));
        }
        body.extend_from_slice(&chunk);
    }
    if !status.is_success() {
        // Never surface a reflected password, OTP or token in a sign-in error.
        if signing_in && matches!(status.as_u16(), 400 | 401 | 403 | 417) {
            return Err(ApiError::new(
                ErrorKind::AuthExpired,
                "Sign-in failed. Check your details and try again.",
            ));
        }
        let message = if signing_in {
            ""
        } else {
            std::str::from_utf8(&body).unwrap_or_default()
        };
        return Err(error::from_response(status.as_u16(), message));
    }
    Ok((body, sid))
}

fn json_body(body: &[u8]) -> Result<Value> {
    if body.is_empty() {
        return Ok(Value::Null);
    }
    serde_json::from_slice(body).map_err(|e| ApiError::parse("a response", e))
}

pub(crate) async fn sign_in_response(request: RequestBuilder) -> Result<(Value, Option<String>)> {
    let (body, sid) = send(request, true).await?;
    Ok((
        json_body(&body)?,
        sid.filter(|s| !s.is_empty() && s != "Guest"),
    ))
}

async fn authenticated(
    session: &mut Session,
    request: RequestBuilder,
    write: bool,
) -> Result<Vec<u8>> {
    let (body, sid) = send(session.authorize(request, write)?, false).await?;
    if let (Session::Cookie { sid: current, .. }, Some(new)) = (session, sid) {
        if new.is_empty() || new == "Guest" {
            return Err(auth::expired());
        }
        *current = new;
    }
    Ok(body)
}

async fn desk(site: &str, session: &mut Session) -> Result<Value> {
    let get = |path: &str| -> Result<RequestBuilder> {
        let request = http()?.get(format!("{site}{path}"));
        Ok(request.header(header::ACCEPT, "text/html"))
    };
    // v15 has its desk at /app, and redirects /desk there or does not know it.
    let page = match authenticated(session, get("/desk")?, false).await {
        Err(e) if matches!(e.kind, ErrorKind::Validation | ErrorKind::NotFound) => {
            authenticated(session, get("/app")?, false).await?
        }
        page => page?,
    };
    let (raw, token) =
        boot::extract(std::str::from_utf8(&page).map_err(|e| ApiError::parse("a desk page", e))?)?;
    if let Session::Cookie { csrf, .. } = session {
        *csrf = token;
    }
    Ok(json!(Boot::from_value(&raw)?))
}

fn is_page(bytes: &[u8]) -> bool {
    let head = String::from_utf8_lossy(&bytes[..bytes.len().min(64)]).to_ascii_lowercase();
    let head = head.trim_start();
    head.starts_with("<!doctype html") || head.starts_with("<html")
}

fn endpoint(site: &str, path: &str, download: bool) -> Result<Url> {
    let bad = || invalid("Use a path on this ERP site.");
    if !(path.starts_with("/api/")
        || download
            && ["/files/", "/private/files/", "/assets/"]
                .iter()
                .any(|prefix| path.starts_with(prefix)))
        || path.contains('#')
        || path.chars().any(char::is_control)
    {
        return Err(bad());
    }
    // Inspect encoded separators too. Document names can themselves contain
    // slashes, so keep their original encoding for the actual request.
    let raw = path.split('?').next().unwrap_or_default();
    let decoded = percent_encoding::percent_decode_str(raw).decode_utf8_lossy();
    if decoded.contains('\\')
        || decoded.chars().any(char::is_control)
        || decoded.split('/').any(|part| matches!(part, "." | ".."))
    {
        return Err(bad());
    }
    let url = Url::parse(&format!("{site}{path}")).map_err(|_| bad())?;
    if url.origin().ascii_serialization() != site {
        return Err(bad());
    }
    Ok(url)
}

fn params(input: &Value) -> Result<&crate::Doc> {
    match input.get("params") {
        Some(Value::Object(p)) => Ok(p),
        None | Some(Value::Null) => {
            static EMPTY: LazyLock<crate::Doc> = LazyLock::new(crate::Doc::new);
            Ok(&EMPTY)
        }
        _ => Err(invalid("Expected an object of request parameters.")),
    }
}

fn pairs(params: &crate::Doc) -> Vec<(&str, String)> {
    params
        .iter()
        .map(|(k, v)| (k.as_str(), value::text(v)))
        .collect()
}

fn upload(site: &str, input: &Value) -> Result<RequestBuilder> {
    let name = field(input, "filename")?;
    if name.contains(['/', '\\']) || name.chars().any(char::is_control) {
        return Err(invalid("Invalid file name."));
    }
    let bytes = STANDARD
        .decode(
            input["content"]
                .as_str()
                .ok_or_else(|| invalid("Missing file contents."))?,
        )
        .map_err(|_| invalid("Invalid file contents."))?;
    let file = multipart::Part::bytes(bytes).file_name(name.to_owned());
    let mut form = multipart::Form::new().part("file", file);
    for (key, value) in pairs(params(input)?) {
        form = form.text(key.to_owned(), value);
    }
    Ok(http()?
        .post(format!("{site}/api/method/upload_file"))
        .multipart(form))
}

fn prepare(site: &str, op: &str, input: &Value) -> Result<(RequestBuilder, bool)> {
    let method = match op {
        "upload" => return Ok((upload(site, input)?, true)),
        "download" => Method::GET,
        "request" => match field(input, "method")? {
            "GET" => Method::GET,
            "POST" => Method::POST,
            "PUT" => Method::PUT,
            "DELETE" => Method::DELETE,
            _ => return Err(invalid("Unsupported request method.")),
        },
        _ => return Err(invalid("Unsupported operation.")),
    };
    let url = endpoint(site, field(input, "path")?, op == "download")?;
    let document = url.path().starts_with("/api/v2/document/");
    let params = params(input)?;
    let request = http()?.request(method.clone(), url);
    let request = match method {
        Method::GET => request.query(&pairs(params)),
        _ if document => request.json(params),
        Method::DELETE => request.query(&pairs(params)),
        _ => request.form(&pairs(params)),
    };
    Ok((request, method != Method::GET))
}

/// Execute one operation. Only a sign-in, rotation or CSRF change returns
/// credentials to the encrypted store. Never replay writes after an error.
pub async fn dispatch(input: &Value) -> Result<Value> {
    let site = route::normalize_site(field(input, "site")?).map_err(invalid)?;
    let op = field(input, "op")?;
    let mut session = match op {
        "oauth_start" => {
            return Ok(json!({"data":auth::start(&site, field(input, "client_id")?)?}));
        }
        "oauth_finish" => auth::finish(&site, input).await?,
        "password" | "otp" => match auth::login(&site, input, op == "otp").await? {
            Login::Challenge(data) => return Ok(json!({"data":data})),
            Login::SignedIn(session) => session,
        },
        _ => Session::load(&site, &input["session"])?,
    };
    let data = match op {
        "oauth_finish" | "password" | "otp" => desk(&site, &mut session).await?,
        "boot" => {
            session.refresh().await?;
            desk(&site, &mut session).await?
        }
        _ => {
            let (request, write) = prepare(&site, op, input)?;
            session.refresh().await?;
            let bytes = authenticated(&mut session, request, write).await?;
            if op == "download" {
                // Frappe answers "nothing to export" and the like with a page. It must not end up in a file.
                let api = input["path"]
                    .as_str()
                    .is_some_and(|p| p.starts_with("/api/"));
                if api && is_page(&bytes) {
                    return Err(ApiError::new(
                        ErrorKind::NotFound,
                        "The server had nothing to put in that file.",
                    ));
                }
                Value::String(STANDARD.encode(bytes))
            } else {
                json_body(&bytes)?
            }
        }
    };
    let mut result = json!({});
    result["data"] = data;
    let stored = json!(session);
    if stored != input["session"] {
        result["session"] = stored;
    }
    Ok(result)
}
