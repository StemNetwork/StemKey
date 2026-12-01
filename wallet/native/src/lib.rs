use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};

mod account;
#[cfg(target_os = "android")]
mod android_rpc;
#[allow(dead_code)]
#[path = "../../../src/l1_proof.rs"]
mod l1_proof;
mod message;
mod payment;
mod proofs;
mod rewards;
mod stem_rpc;

fn account_index(body: &Value) -> Result<u32> {
    match body.get("account_index") {
        None => Ok(0),
        Some(index) => u32::try_from(index.as_u64().context("Invalid CKB account index")?).context("Invalid CKB account index"),
    }
}

#[cfg(all(feature = "test-transport", not(target_os = "android")))]
#[doc(hidden)]
pub use stem_rpc::with_test_transport;

pub fn request(action: &str, body: Value, secret: &[u8]) -> Result<Value> {
    match action {
        "mnemonic" => Ok(json!(account::generate()?)),
        "validate_mnemonic" => {
            account::mnemonic(std::str::from_utf8(secret)?)?;
            Ok(Value::Null)
        }
        "wallet_identity" => Ok(json!(payment::hex(&account::arguments(&account::key(secret, 0)?)))),
        "account_public_key" => {
            let key = account::key(secret, account_index(&body)?)?;
            Ok(json!(payment::hex(&account::public_key(&key))))
        }
        "account" => {
            let profile = payment::Profile::read(body.get("profile").unwrap_or(&body))?;
            let index = account_index(&body)?;
            let args = account::arguments(&account::key(secret, index)?);
            Ok(json!({
                "account_index": index,
                "args": payment::hex(&args),
                "ckb": account::ckb_address(&profile.ckb.hrp, &account::ckb_lock(args))?,
                "stem": account::stem_address(&profile.stem.network, args)?,
                "ckb_lock": ckb_jsonrpc_types::Script::from(account::ckb_lock(args)),
                "stem_lock_hash": payment::hex(account::stem_lock(&profile.stem.lock_code, args).calc_script_hash().as_slice()),
            }))
        }
        "profile" => {
            payment::Profile::read(&body)?;
            Ok(Value::Null)
        }
        "message_review" => message::review(&body),
        "message_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            message::sign(&body, &key)
        }
        "message_verify" => message::verify(&body),
        "normalize_recipient" => {
            let profile = payment::Profile::read(body.get("profile").context("Missing network profile")?)?;
            let address = body["address"].as_str().context("Missing recipient address")?.trim();
            let canonical = match body["chain"].as_str() {
                Some("ckb") => account::ckb_address(&profile.ckb.hrp, &account::parse_ckb(&profile.ckb.hrp, address)?)?,
                Some("stem") => payment::stem_spaces::recipient(&profile, address)?.1,
                _ => anyhow::bail!("Unknown recipient network"),
            };
            Ok(json!(canonical))
        }
        "lane" => payment::route(&body),
        "vault_point" => payment::vault_point(&body),
        "spores" => payment::spore::assets(&body),
        "spore_preview" => payment::spore::preview(&body),
        "spore_artwork" => payment::spore::artwork(&body),
        "spore_release" => payment::spore::verify_release(&body),
        "vault_release" => payment::vault::verify_release(&body),
        "vault_payout_route" => payment::vault::payout_route(&body),
        "vault_payout_prepare" => payment::vault::payout(body, None),
        "vault_payout_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::vault::payout(body, Some(&key))
        }
        "intercell_routes" => payment::intercell::routes(&body),
        "intercell_destination" => payment::intercell::destination(&body),
        "intercell_consumed_message" => payment::intercell::consumed_message(&body),
        "intercell_delivery" => payment::intercell::verify_delivery(&body),
        "stake_routes" => payment::staking::routes(&body),
        "stake_delegation_position" => payment::staking::delegation_position(&body),
        "stake_position_origin" => payment::staking::position_origin(&body),
        "stake_reward_registry_event" => payment::staking::reward_registry_event(&body),
        "stake_summary" => payment::staking::summary(body),
        "stake_reward_balance" => rewards::balance(&body),
        "stake_reward_epochs" => rewards::closed_epochs(&body),
        "stake_reward_discover" => rewards::discover(&body),
        "stake_reward_plan" => rewards::plan(&body),
        "markets" => payment::markets::routes(&body),
        "market_snapshot" => payment::markets::snapshot(&body),
        "market_programs" => payment::markets::programs(&body),
        "market_fee_balance" => payment::markets::fee_balance(body),
        "market_prepare" => payment::markets::trade(body, None),
        "market_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::markets::trade(body, Some(&key))
        }
        "assets" => payment::xudt::assets(&body),
        "ckb_payment_tokens" => payment::xudt::ckb_assets(&body),
        "ckb_payment_token_balance" => payment::xudt::ckb_balance(body),
        "check_ckb_payment_token_dependency" => payment::xudt::check_ckb_dependency(&body),
        "collectibles" => payment::collectible::catalog(body),
        "collectible_prepare" => payment::collectible::plan(body, None),
        "collectible_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::collectible::plan(body, Some(&key))
        }
        "capped_tokens" => payment::capped::catalog(body),
        "capped_token_prepare" => payment::capped::plan(body, None),
        "capped_swap_prepare" => payment::capped::swap::plan(body, None),
        "capped_swap_lock_hash" => payment::capped::swap::offer_lock_hash(body),
        "capped_swap_sign" | "capped_swap_quote" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            if action == "capped_swap_quote" {
                payment::capped::swap::quote(body, &key)
            } else {
                payment::capped::swap::plan(body, Some(&key))
            }
        }
        "capped_token_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::capped::plan(body, Some(&key))
        }
        "xudt_balances" => payment::xudt::balances(body),
        "balance" => payment::balance(body),
        "governance_location" => payment::governance::location(&body),
        "governance_inspect" => payment::governance::inspect(&body),
        "governance_invitation" => payment::governance::invitation(&body),
        "governance_holdings" => payment::governance::holdings(&body),
        "governance_prepare" => payment::governance::plan(body, None),
        "governance_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::governance::plan(body, Some(&key))
        }
        "space_policy" if payment::stem_spaces::native_definition(&body["definition"]) => payment::stem_spaces::policy(&body),
        "space_balance" if payment::stem_spaces::native_definition(&body["definition"]) => payment::stem_spaces::balance(&body),
        "space_compose" if payment::stem_spaces::native_definition(&body["definition"]) => payment::stem_spaces::compose(body),
        "space_inspect" if payment::stem_spaces::native_proposal(&body["packet"]) => payment::stem_spaces::inspect(&body),
        "space_merge" if payment::stem_spaces::native_proposal(&body["packet"]) => payment::stem_spaces::merge(&body),
        "space_finalize" if payment::stem_spaces::native_proposal(&body["packet"]) => payment::stem_spaces::finalize(&body),
        "space_policy" => payment::spaces::policy(&body),
        "space_ckb_discover_spend" => payment::spaces::discover_spend(&body),
        "space_stem_discover_spend" => proofs::stem_vault_spend(&body),
        "space_balance" => payment::spaces::balance(&body),
        "space_dependency_points" => payment::spaces::dependency_points(&body),
        "space_dependency_program" => payment::spaces::dependency_program(&body),
        "space_compose" => payment::spaces::compose(body),
        "space_inspect" => payment::spaces::inspect(&body),
        "space_merge" => payment::spaces::merge(&body),
        "space_approve" | "space_ballot" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            match action {
                "space_approve" if payment::stem_spaces::native_proposal(&body["packet"]) => {
                    payment::stem_spaces::approve(&body, &key)
                }
                "space_ballot" if payment::stem_spaces::native_proposal(&body["packet"]) => payment::stem_spaces::ballot(&body, &key),
                "space_approve" => payment::spaces::approve(&body, &key),
                _ => payment::spaces::ballot(&body, &key),
            }
        }
        "space_finalize" => payment::spaces::finalize(&body),
        "space_confirm" => payment::spaces::confirm(&body),
        "funding_cells" => payment::funding_cells(body),
        "balance_inventory" => payment::balance_inventory(body),
        "contract_review" => payment::contract::review(&body, None),
        "contract_merge" => payment::contract::merge(&body),
        "contract_backup_check" => payment::contract::check_backup(&body),
        "contract_ckb_references" => payment::contract::ckb_references(&body),
        "contract_ckb_group_points" => payment::contract::ckb_group_points(&body),
        "ckb_cellbase_mature" => payment::contract::ckb_cellbase_mature(&body),
        "contract_sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::contract::review(&body, Some(&key))
        }
        "batch_funding_cells" => payment::batch::funding_cells(body),
        "native_payment_assets" => payment::batch::native_asset_catalog(body),
        "consolidation_cells" => payment::batch::consolidation::funding_cells(body),
        "consolidation_native_requirements" => payment::batch::consolidation::native_requirements(body),
        "website_funding_cells" => payment::batch::consolidation::website_funding(body),
        "normalize_watch_address" => payment::watch::normalize(&body),
        "watch_address" => payment::watch::descriptor(&body),
        "watch_balance" => payment::watch::balance(body),
        "prepare" => payment::payment(body, None),
        "sign" => {
            ensure!(!secret.is_empty(), "Wallet is locked");
            let key = account::key(secret, account_index(&body)?)?;
            payment::payment(body, Some(&key))
        }
        "prove_live" => proofs::live(&body),
        "prove_execution" => proofs::execution(&body),
        "prove_deposit" => proofs::deposit(&body),
        "prove_registry_progress" => proofs::registry_progress(&body),
        "prove_intercell" => proofs::intercell(&body),
        "prove_lane" => proofs::lane(&body),
        "checkpoint" => proofs::checkpoint(&body),
        "stem_watch_height" => stem_rpc::watch_height(&body),
        "stem_wallet_cells" => stem_rpc::wallet_cells(&body),
        "stem_wallet_execution" => stem_rpc::wallet_execution(&body),
        "stem_wallet_activity" => stem_rpc::wallet_activity(&body),
        "stem_wallet_asset_details" => stem_rpc::wallet_asset_details(&body),
        "ckb_script_hash" => {
            let decoded: ckb_jsonrpc_types::Script = serde_json::from_value(body)?;
            let packed: ckb_types::packed::Script = decoded.into();
            Ok(json!(payment::hex(packed.calc_script_hash().as_slice())))
        }
        "ckb_transaction_hash" => {
            let decoded: ckb_jsonrpc_types::Transaction = serde_json::from_value(body)?;
            let packed: ckb_types::packed::Transaction = decoded.into();
            Ok(json!(payment::hex(packed.calc_tx_hash().as_slice())))
        }
        "stem_query" => stem_rpc::query(&body),
        "stem_header_time" => stem_rpc::header_time(&body),
        "stem_submit" => {
            let tx = body.get("transaction").and_then(Value::as_str).context("Missing STEM transaction")?;
            stem_rpc::submit(&body, &payment::unhex(tx)?)
        }
        _ => anyhow::bail!("Unknown wallet operation"),
    }
}

use ckb_types::prelude::Entity;

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_stem_wallet_NativeWallet_call(
    mut env: jni::JNIEnv,
    _object: jni::objects::JObject,
    action: jni::objects::JString,
    body: jni::objects::JString,
    secret: jni::objects::JByteArray,
) -> jni::sys::jstring {
    use zeroize::Zeroizing;

    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Value> {
        android_rpc::initialize(&env)?;
        let action: String = env.get_string(&action)?.into();
        let body: String = env.get_string(&body)?.into();
        let secret = Zeroizing::new(env.convert_byte_array(&secret)?);
        request(&action, serde_json::from_str(&body)?, &secret)
    }));
    let response = match result {
        Ok(Ok(value)) => json!({"result": value}),
        Ok(Err(error)) => json!({"error": error.to_string()}),
        Err(_) => json!({"error": "Native wallet operation failed"}),
    };
    env.new_string(response.to_string()).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

#[cfg(test)]
mod tests;
