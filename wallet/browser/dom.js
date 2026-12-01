export function element(tag, properties, ...children) {
    const node = document.createElement(tag);
    Object.assign(node, properties);
    node.append(...children.filter(child => child != null));
    return node;
}

export const heading = (title, subtitle) => element("div", { className: "heading" },
    element("div", {}, element("h1", {}, title), subtitle ? element("p", { className: "muted" }, subtitle) : null));
export const card = (title, ...children) => element("section", { className: "card stack" }, element("h2", {}, title), ...children);
export const caption = value => element("p", { className: "muted" }, value);
export const row = (...items) => element("div", { className: "row" }, ...items);
export const field = (label, control) => element("label", {}, label, control);

export function detailOpener(key, button) {
    button.dataset.detailOpener = key;
    return button;
}

export function walletIcon(name) {
    const icon = element("span", { className: "wallet-glyph" });
    icon.setAttribute("aria-hidden", "true");
    icon.style.setProperty("--glyph", `url("icons/${name}.svg")`);
    return icon;
}
