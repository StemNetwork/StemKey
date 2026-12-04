import { element } from "./dom.js";
import qrcode from "./transfer-qr.js";

export function walletQr(value, label) {
    const qr = qrcode(0, "M");
    qr.addData(value);
    qr.make();
    const modules = qr.getModuleCount();
    const pixels = 5;
    const quiet = 4;
    const size = (modules + 2 * quiet) * pixels;
    const canvas = element("canvas", { className: "transfer-qr", width: size, height: size, role: "img", ariaLabel: label });
    const drawing = canvas.getContext("2d");
    drawing.fillStyle = "#fff";
    drawing.fillRect(0, 0, size, size);
    drawing.fillStyle = "#000";
    for (let y = 0; y < modules; y++) {
        for (let x = 0; x < modules; x++) {
            if (qr.isDark(y, x)) drawing.fillRect((x + quiet) * pixels, (y + quiet) * pixels, pixels, pixels);
        }
    }
    return canvas;
}
