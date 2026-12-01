import { Transaction, hexFrom } from "@ckb-ccc/core";

// CCC's transaction encoder accepts camelCase fields. RPC uses snake_case.
const point = (value) => ({ txHash: value.tx_hash, index: value.index });
const depType = (value) => {
  if (value === "dep_group") return "depGroup";
  if (value === "code") return value;
  throw new Error(`Invalid CKB dependency type: ${value}`);
};
const script = (value) => value == null ? undefined : ({
  codeHash: value.code_hash,
  hashType: value.hash_type,
  args: value.args,
});

export function buildTransaction(raw) {
  const transaction = Transaction.from({
    version: raw.version,
    cellDeps: raw.cell_deps.map((dep) => ({ outPoint: point(dep.out_point), depType: depType(dep.dep_type) })),
    headerDeps: raw.header_deps,
    inputs: raw.inputs.map((input) => ({ previousOutput: point(input.previous_output), since: input.since })),
    outputs: raw.outputs.map((output) => ({
      capacity: output.capacity,
      lock: script(output.lock),
      type: script(output.type),
    })),
    outputsData: raw.outputs_data,
    witnesses: raw.witnesses,
  });
  return { hash: transaction.hash(), molecule: hexFrom(transaction.toBytes()) };
}
