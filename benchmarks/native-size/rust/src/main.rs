use aws_sdk_dynamodb::{types::AttributeValue, Client};
use lambda_runtime::{service_fn, Error, LambdaEvent};
use serde_json::{json, Value};
use tokio::sync::OnceCell;

static CLIENT: OnceCell<Client> = OnceCell::const_new();

// Built on the first invocation, as in the Kotlin versions, so the startup numbers compare.
async fn client() -> &'static Client {
    CLIENT
        .get_or_init(|| async { Client::new(&aws_config::load_from_env().await) })
        .await
}

async fn handle(event: LambdaEvent<Value>) -> Result<Value, Error> {
    let id = event.payload["id"].as_str().ok_or("no id")?.to_string();
    let output = client()
        .await
        .get_item()
        .table_name("bench-table")
        .key("pk", AttributeValue::S(id))
        .send()
        .await?;
    let value = output
        .item()
        .and_then(|item| item.get("value"))
        .and_then(|value| value.as_s().ok());
    Ok(json!({ "value": value }))
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Error> {
    lambda_runtime::run(service_fn(handle)).await
}
