import assert from "node:assert/strict";
import test from "node:test";
import { Transaction } from "@ckb-ccc/core";
import { buildTransaction } from "./transaction.mjs";

test("CCC encodes the CKB transaction fields and rejects a malformed outpoint", () => {
  const tx = {
    version: "0x0",
    cell_deps: [{ out_point: { tx_hash: "0x" + "03".repeat(32), index: "0x0" }, dep_type: "dep_group" }],
    header_deps: [],
    inputs: [{ previous_output: { tx_hash: "0x" + "06".repeat(32), index: "0x0" }, since: "0x0" }],
    outputs: [{
      capacity: "0x2540be400",
      lock: { code_hash: "0x" + "07".repeat(32), hash_type: "type", args: "0x" + "08".repeat(20) },
      type: null,
    }],
    outputs_data: ["0x"],
    witnesses: ["0x"],
  };
  const assembled = buildTransaction(tx);
  assert.match(assembled.molecule, /^0x[0-9a-f]+$/);
  assert.match(assembled.hash, /^0x[0-9a-f]{64}$/);
  assert.equal(Transaction.fromBytes(assembled.molecule).cellDeps[0].depType, "depGroup");
  assert.throws(() => buildTransaction({ ...tx, cell_deps: [{ ...tx.cell_deps[0], dep_type: "other" }] }),
    /Invalid CKB dependency type/);
  assert.equal(buildTransaction({ ...tx, witnesses: ["0x00"] }).hash, assembled.hash);
  assert.notEqual(buildTransaction({ ...tx, witnesses: ["0x00"] }).molecule, assembled.molecule);
  tx.inputs[0].previous_output.tx_hash = "0x01";
  assert.throws(() => buildTransaction(tx));
});

test("CCC preserves the original xUDT Type and the full little-endian amount", () => {
  const lock = { code_hash: "0x" + "09".repeat(32), hash_type: "data1", args: "0x01" };
  const type = { code_hash: "0x" + "10".repeat(32), hash_type: "data1", args: "0x" + "11".repeat(32) };
  // 2^64 is above the JavaScript safe integer range.
  const amount = "0x" + "00".repeat(8) + "01" + "00".repeat(7);
  const tx = {
    version: "0x0",
    cell_deps: [{ out_point: { tx_hash: "0x" + "12".repeat(32), index: "0x0" }, dep_type: "code" }],
    header_deps: [],
    inputs: [{ previous_output: { tx_hash: "0x" + "13".repeat(32), index: "0x3" }, since: "0x0" }],
    outputs: [{ capacity: "0x9502f9000", lock, type }],
    outputs_data: [amount],
    witnesses: ["0x"],
  };
  const assembled = buildTransaction(tx);
  assert.match(assembled.molecule, new RegExp(amount.slice(2)));
  assert.match(assembled.molecule, new RegExp(type.code_hash.slice(2)));
  assert.notEqual(buildTransaction({ ...tx, outputs: [{ ...tx.outputs[0], type: null }] }).hash, assembled.hash);
});

test("CCC preserves Spore custody data and the extra CoBuild witness", () => {
  const lock = { code_hash: "0x" + "12".repeat(32), hash_type: "data2", args: "0x1234" };
  const type = { code_hash: "0x" + "13".repeat(32), hash_type: "data1", args: "0x" + "14".repeat(32) };
  const data = "0x" + "15".repeat(4500);
  const cobuild = "0x010000ff18000000";
  const tx = {
    version: "0x0",
    cell_deps: [],
    header_deps: [],
    inputs: [0, 1].map((index) => ({
      previous_output: { tx_hash: "0x" + "16".repeat(32), index: "0x" + index },
      since: "0x0",
    })),
    outputs: [{ capacity: "0x8bb2c97000", lock, type }],
    outputs_data: [data],
    witnesses: ["0x", "0x", cobuild],
  };
  const { molecule } = buildTransaction(tx);
  const decoded = Transaction.fromBytes(molecule);
  assert.deepEqual(decoded.witnesses, tx.witnesses);
  assert.deepEqual(decoded.outputsData, tx.outputs_data);
  assert.equal(decoded.outputs[0].lock.hashType, lock.hash_type);
});
