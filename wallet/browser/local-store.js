const blank = () => ({ vault: null, profile: null, account: 0, accounts: ["Account 1"], ckbReceipts: [], stemReceipts: [] });
const openBook = new Promise((resolve, reject) => {
    const request = indexedDB.open("stem-wallet-local", 1);
    request.onupgradeneeded = () => request.result.createObjectStore("wallet");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
});

export async function load() {
    const db = await openBook;
    return new Promise((resolve, reject) => {
        const request = db.transaction("wallet").objectStore("wallet").get("book");
        request.onsuccess = () => resolve({ ...blank(), ...request.result });
        request.onerror = () => reject(request.error);
    });
}

export function update(edit) {
    return navigator.locks.request("stem-wallet-local", async () => {
        const book = await load();
        edit(book);
        const db = await openBook;
        await new Promise((resolve, reject) => {
            const changes = db.transaction("wallet", "readwrite", { durability: "strict" });
            changes.oncomplete = resolve;
            changes.onabort = () => reject(changes.error ?? new Error("Unable to save the browser wallet."));
            changes.objectStore("wallet").put(book, "book");
        });
        return book;
    });
}
