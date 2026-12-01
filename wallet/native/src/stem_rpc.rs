//! Minimal Android client for the Jolteon request endpoint.
use std::{
    collections::BTreeSet,
    io::{Read, Write},
    net::{TcpStream, ToSocketAddrs},
    time::Duration,
};

use anyhow::{Context, Result, ensure};
use prost::Message;
use serde_json::{Value, json};

use crate::payment::unhex;

const WATCH_HEIGHT: u32 = 26;
const WALLET_CELLS: u32 = 27;
const WALLET_EXECUTION: u32 = 28;
const WALLET_ACTIVITY: u32 = 29;

#[derive(Clone, Message)]
struct Frame {
    #[prost(uint32, tag = "1")]
    sender: u32,
    #[prost(uint32, tag = "2")]
    kind: u32,
    #[prost(bytes, tag = "3")]
    body: Vec<u8>,
}

#[cfg(all(feature = "test-transport", not(target_os = "android")))]
type TestTransport = Box<dyn FnMut(u32, &[u8]) -> Result<Value>>;

#[cfg(all(feature = "test-transport", not(target_os = "android")))]
thread_local! {
    static TEST_TRANSPORT: std::cell::RefCell<Option<TestTransport>> = const { std::cell::RefCell::new(None) };
}

#[cfg(all(feature = "test-transport", not(target_os = "android")))]
pub fn with_test_transport<T>(
    transport: impl FnMut(u32, &[u8]) -> Result<Value> + 'static,
    test: impl FnOnce() -> Result<T>,
) -> Result<T> {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            TEST_TRANSPORT.with(|entry| {
                entry.borrow_mut().take();
            });
        }
    }
    TEST_TRANSPORT.with(|entry| {
        let mut active = entry.borrow_mut();
        ensure!(active.is_none(), "Nested wallet test transport");
        *active = Some(Box::new(transport));
        Ok(())
    })?;
    let _reset = Reset;
    test()
}

pub(crate) fn exchange(body: &Value, kind: u32, packet: Vec<u8>) -> Result<Value> {
    #[cfg(all(feature = "test-transport", not(target_os = "android")))]
    if let Some(reply) = TEST_TRANSPORT.with(|entry| entry.borrow_mut().as_mut().map(|reply| reply(kind, &packet))) {
        return checked_reply(reply?);
    }
    if let Some(_endpoint) = body["https_rpc"].as_str() {
        #[cfg(target_os = "android")]
        return checked_reply(crate::android_rpc::exchange(_endpoint, kind, &packet)?);
        #[cfg(not(target_os = "android"))]
        anyhow::bail!("STEM HTTPS transport is unavailable outside Android");
    }
    let host = body["host"].as_str().context("Missing STEM host")?;
    let port = body["port"].as_u64().context("Missing STEM port")?;
    let mut addresses = (host, u16::try_from(port)?).to_socket_addrs()?;
    let timeout = Duration::from_secs(10);
    let address = addresses.next().context("STEM host has no address")?;
    let mut socket = TcpStream::connect_timeout(&address, timeout).context("STEM node is unreachable")?;
    socket.set_read_timeout(Some(timeout))?;
    socket.set_write_timeout(Some(timeout))?;

    let frame = Frame { sender: u32::MAX, kind, body: packet }.encode_to_vec();
    socket.write_all(&u32::try_from(frame.len())?.to_be_bytes())?;
    socket.write_all(&frame)?;
    let mut length = [0; 4];
    socket.read_exact(&mut length)?;
    let length = u32::from_be_bytes(length) as usize;
    ensure!((1..=24 * 1024 * 1024).contains(&length), "Invalid STEM reply length");
    let mut reply = vec![0; length];
    socket.read_exact(&mut reply)?;
    checked_reply(serde_json::from_slice(&reply).context("Invalid STEM reply")?)
}

fn checked_reply(reply: Value) -> Result<Value> {
    if let Some(error) = reply["error"].as_str() {
        anyhow::bail!("{error}");
    }
    Ok(reply)
}

pub(crate) fn watch_height(body: &Value) -> Result<Value> {
    let since = body["height"].as_u64().context("Missing previous STEM height")?;
    let reply = exchange(body, WATCH_HEIGHT, since.to_le_bytes().to_vec())?;
    Ok(json!({"height": reply["height"].as_u64().context("Invalid STEM height response")?}))
}

pub(crate) fn query(body: &Value) -> Result<Value> {
    let query = json!({
        "path": body["path"],
        "data": body["data"],
        "height": body["height"],
        "prove": body["prove"],
    });
    let reply = exchange(body, 25, serde_json::to_vec(&query)?)?;
    let hex = reply["value"].as_str().context("Missing STEM query value")?;
    Ok(json!({
        "height": reply["height"],
        "value": serde_json::from_slice::<Value>(&unhex(hex)?)?,
    }))
}

pub(crate) fn header_time(body: &Value) -> Result<Value> {
    let query = json!({"path": "/stem/header", "data": "0x", "height": 0, "prove": false});
    let reply = exchange(body, 25, serde_json::to_vec(&query)?)?;
    let raw = unhex(reply["value"].as_str().context("Missing STEM Header bytes")?)?;
    let header = stem_ledger::block::Header::decode(&raw)?;
    ensure!(Some(header.context.height) == reply["height"].as_u64(), "STEM Header height differs from the reported tip");
    Ok(json!({ "height": header.context.height, "timestamp_ms": header.context.timestamp_ms }))
}

pub(crate) fn wallet_cells(body: &Value) -> Result<Value> {
    let (mode, key_length) = match body["path"].as_str() {
        Some("/stem/wallet-cells") => (0, 32),
        Some("/stem/wallet-asset-cells") => (1, 64),
        Some("/stem/wallet-spore-cells") => (2, 64),
        Some("/stem/wallet-capped-cells") => (3, 64),
        Some("/stem/wallet-collectible-cells") => (4, 64),
        Some("/stem/wallet-lock-snapshot") => (5, 32),
        _ => anyhow::bail!("Unknown wallet Cell scan"),
    };
    let stem = &body["profile"]["stem"];
    let key = unhex(body["key"].as_str().context("Missing wallet Cell key")?)?;
    ensure!(key.len() == key_length, "Invalid wallet Cell key");
    let request = [&[mode][..], &wallet_identity(stem)?[..], &key].concat();
    // Foreground review can overlap a background balance scan on a busy replica.
    // Retry only the explicit overload response on this read-only route.
    let mut reply = exchange(stem, WALLET_CELLS, request.clone());
    for backoff in [50, 150, 400, 800] {
        if !reply.as_ref().is_err_and(|error| error.to_string().starts_with("Wallet readers are busy")) {
            break;
        }
        std::thread::sleep(Duration::from_millis(backoff));
        reply = exchange(stem, WALLET_CELLS, request.clone());
    }
    let reply = reply?;
    ensure!(
        reply["height"].is_u64() && reply["cells"].as_array().is_some_and(|cells| cells.len() <= 4096),
        "Invalid wallet Cell snapshot"
    );
    Ok(reply)
}

fn hash(value: &Value) -> Result<[u8; 32]> {
    unhex(value.as_str().context("Missing wallet hash")?)?.try_into().map_err(|_| anyhow::anyhow!("Invalid wallet hash length"))
}

fn wallet_identity(stem: &Value) -> Result<[u8; 64]> {
    let mut result = [0; 64];
    result[..32].copy_from_slice(&hash(&stem["network"])?);
    result[32..].copy_from_slice(&hash(&stem["genesis"])?);
    Ok(result)
}

pub(crate) fn wallet_execution(body: &Value) -> Result<Value> {
    let stem = &body["profile"]["stem"];
    let from = body["from"].as_u64().context("Missing wallet execution start height")?;
    let through = body["through"].as_u64().context("Missing wallet execution end height")?;
    ensure!(from > 0 && from <= through, "Invalid wallet execution range");
    let ids = body["ids"].as_array().context("Missing wallet transaction IDs")?;
    ensure!((1..=16).contains(&ids.len()), "Invalid wallet transaction ID count");
    let mut wanted = BTreeSet::new();
    let mut request = wallet_identity(stem)?.to_vec();
    request.extend_from_slice(&from.to_le_bytes());
    request.extend_from_slice(&through.to_le_bytes());
    for id in ids {
        let id = hash(id)?;
        ensure!(wanted.insert(id), "Duplicate wallet transaction ID");
        request.extend_from_slice(&id);
    }
    let reply = exchange(stem, WALLET_EXECUTION, request)?;
    let height = reply["height"].as_u64().context("Invalid wallet execution tip")?;
    let positions = reply["positions"].as_array().context("Missing wallet transaction positions")?;
    ensure!(positions.len() <= ids.len(), "Too many wallet transaction positions");
    if height < from {
        ensure!(reply["scanned_through"].is_null() && positions.is_empty(), "Execution scan exceeds the reported tip");
        return Ok(reply);
    }
    let last = reply["scanned_through"].as_u64().context("Missing wallet execution progress")?;
    ensure!((from..=through.min(height).min(from.saturating_add(255))).contains(&last), "Invalid wallet execution progress");
    for position in positions {
        let at = position["height"].as_u64().context("Invalid wallet transaction height")?;
        ensure!(
            (from..=last).contains(&at)
                && position["index"].as_u64().is_some_and(|index| index <= i32::MAX as u64)
                && wanted.remove(&hash(&position["id"])?),
            "Invalid wallet transaction position"
        );
    }
    Ok(reply)
}

pub(crate) fn wallet_activity(body: &Value) -> Result<Value> {
    let stem = &body["profile"]["stem"];
    let through = body["through"].as_u64().context("Missing wallet activity anchor")?;
    let limit = body["limit"].as_u64().context("Missing wallet activity page size")?;
    ensure!((1..=24).contains(&limit), "Invalid wallet activity page size");
    let mut request = wallet_identity(stem)?.to_vec();
    request.extend_from_slice(&hash(&body["lock"])?);
    request.extend_from_slice(&through.to_le_bytes());
    request.push(limit as u8);
    if !body["type_hash"].is_null() {
        let units = body["asset_units"].as_u64().context("Missing asset unit selector")?;
        ensure!(matches!(units, 1 | 2), "Invalid asset unit selector");
        request.push(units as u8);
        request.extend_from_slice(&hash(&body["type_hash"])?);
    }
    if let Some(cursor) = body["after"].as_str() {
        let bytes = unhex(cursor)?;
        ensure!(through > 0 && bytes.len() == 40, "Invalid wallet activity cursor");
        request.extend_from_slice(&bytes);
    }
    let reply = exchange(stem, WALLET_ACTIVITY, request)?;
    let reported = reply["through"].as_u64().context("Missing wallet activity height")?;
    ensure!(reported == through, "Wallet activity changed its anchor");
    let entries = reply["entries"].as_array().context("Missing wallet activity entries")?;
    ensure!(entries.len() <= limit as usize, "Too many wallet activity entries");
    Ok(reply)
}

pub(crate) fn wallet_asset_details(body: &Value) -> Result<Value> {
    let stem = &body["profile"]["stem"];
    let id = hash(&body["id"])?;
    let height = body["height"].as_u64().context("Missing transaction height")?;
    let mut request = wallet_identity(stem)?.to_vec();
    request.extend_from_slice(&hash(&body["lock"])?);
    request.extend_from_slice(&height.to_le_bytes());
    request.extend_from_slice(&id);
    let reply = exchange(stem, WALLET_ACTIVITY, request)?;
    ensure!(reply["height"].as_u64() == Some(height) && hash(&reply["id"])? == id,
        "Wallet asset details returned a different transaction");
    let covered = reply["covered"].as_bool().context("Missing transaction asset coverage")?;
    let touched = reply["touched"].as_bool().context("Missing transaction address coverage")?;
    let assets = reply["assets"].as_array().context("Missing transaction asset details")?;
    let more = reply["more"].as_u64().context("Missing extra transaction asset count")?;
    ensure!(assets.len() <= 16 && (!touched || covered) && (touched || (assets.is_empty() && more == 0)),
        "Invalid transaction asset details");
    if let Some(capacity) = reply.get("capacity") {
        ensure!(touched && ["spent", "received"].iter().all(|key| capacity[*key].as_str()
            .is_some_and(|value| value.parse::<u128>().is_ok())), "Invalid transaction capacity effects");
    }
    let mut types = BTreeSet::new();
    for asset in assets {
        ensure!(types.insert(hash(&asset["type"])?), "Duplicate transaction asset type");
    }
    Ok(reply)
}

pub(crate) fn submit(body: &Value, transaction: &[u8]) -> Result<Value> {
    let reply = exchange(body, 20, transaction.to_vec())?;
    let digest = reply["admitted"].as_str().context("Missing STEM admission digest")?;
    ensure!(unhex(digest)? == ckb_hash::blake2b_256(transaction), "STEM admission digest differs");
    Ok(reply)
}

#[cfg(all(test, feature = "test-transport", not(target_os = "android")))]
mod tests {
    use crate::payment::hex;

    use super::*;

    #[test]
    fn cell_snapshot_retries_reader_contention() -> Result<()> {
        let mut calls = 0;
        with_test_transport(
            move |kind, request| {
                assert_eq!(kind, WALLET_CELLS);
                assert_eq!(request.len(), 97);
                calls += 1;
                Ok(if calls == 1 {
                    json!({ "error": "Wallet readers are busy: no permits available" })
                } else {
                    json!({ "height": 15, "cells": [] })
                })
            },
            || {
                let body = json!({ "profile": { "stem": {
                    "network": hex(&[3; 32]), "genesis": hex(&[4; 32]),
                } }, "path": "/stem/wallet-cells", "key": hex(&[5; 32]) });
                assert_eq!(wallet_cells(&body)?["height"], 15);
                Ok(())
            },
        )
    }
}
