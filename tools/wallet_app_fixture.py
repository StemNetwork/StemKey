#!/usr/bin/env python3
"""Serve wallet app acceptance pages on two separate HTTPS origins."""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from html import escape
import ssl
from threading import Thread


def page(peer):
    return """<!doctype html>
<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<style>
body { background: #122938; color: #ecf7f6; font-family: sans-serif; padding: 28px 22px; }
h1 { font-size: 32px; margin: 14px 0; } p { line-height: 1.55; color: #b6d1d4; }
button { background: #a1e6d0; color: #112f36; border: 0; border-radius: 12px; padding: 14px 18px; font-size: 16px; }
code { display: block; margin-top: 20px; overflow-wrap: anywhere; }
label { display: block; margin-top: 24px; } input { display: block; margin-top: 8px; padding: 10px; }
a { display: inline-block; margin-top: 20px; color: #a1e6d0; }
</style>
<h1>Studio ledger</h1>
<p>Connect your wallet to review studio payments and community approvals.</p>
<button type="button" id="connect">Connect wallet</button><code id="status"></code>
<label for="order-note">Order note</label><input id="order-note" autocomplete="off">
<a href="/invoice">View invoice</a>
<script>
const wallet = window.StemWallet;
const status = document.querySelector('#status');
window.fixture = {
  frames: [], responses: {},
  send: request => wallet.postMessage(JSON.stringify(request))
};
wallet.onmessage = event => {
  const reply = JSON.parse(event.data);
  fixture.responses[reply.id] = reply;
  status.textContent = reply.error || (reply.id === 'connect' ? 'Wallet connected' : '');
};
window.addEventListener('message', event => {
  if (['blocked', 'replied', 'cross-origin', 'injected'].includes(event.data)) fixture.frames.push(event.data);
});
document.querySelector('#connect').onclick = () => fixture.send({ id: 'connect', method: 'connect' });
</script>
<iframe hidden src="/frame"></iframe><iframe hidden src="%s/foreign"></iframe>""" % escape(peer, quote=True)


def handler(peer):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            match self.path.partition("?")[0]:
                case "/" | "/invoice":
                    body = page(peer)
                case "/browser":
                    body = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Workshop Supply</title>
<style>
  body{margin:0;background:#f6f5ef;color:#20312b;font:18px/1.5 system-ui,sans-serif}
  header{padding:26px max(30px,calc((100% - 1000px)/2));font-weight:700;border-bottom:1px solid #d4ddd5}
  main{max-width:680px;margin:72px auto;padding:0 24px}
  article{border:1px solid #d4ddd5;border-radius:18px;background:#fff;padding:30px}
  h1{font-size:38px;letter-spacing:-.035em;margin:0 0 26px}
  h2{font-size:22px;margin:0 0 8px} p{margin:0 0 8px;color:#4f6259}
  .status{margin-top:24px;padding:16px;border-radius:10px;background:#e2efe5}
  output{font:14px ui-monospace,monospace;overflow-wrap:anywhere}
</style>
<header>Workshop Supply</header>
<main><h1 id="heading">Checkout</h1><article><h2 id="order">Workshop lighting order</h2><p id="summary">STEM · 125 CKB</p>
<div class="status"><strong id="status">Connect Stem Wallet</strong><br><output id="transaction"></output></div>
</article></main>
<script>
window.fixture = {
  send: (extension, message) => chrome.runtime.sendMessage(extension, message),
  contract: () => {
    document.querySelector('#heading').textContent = 'Token issuance';
    document.querySelector('#order').textContent = 'Issue 250 workshop credits';
    document.querySelector('#summary').textContent = 'STEM · Capped token';
  },
  ckbContract: () => {
    document.querySelector('#heading').textContent = 'Register title';
    document.querySelector('#order').textContent = 'Record a workshop title';
    document.querySelector('#summary').textContent = 'Nervos L1 · Type ID';
  },
  funding: (stem, ckb) => {
    document.querySelector('#heading').textContent = 'Funding Cells';
    document.querySelector('#order').textContent = 'Connected account';
    document.querySelector('#summary').textContent = `STEM · ${stem} available Cells　 Nervos L1 · ${ckb} available Cells`;
    window.fixture.show('Funding access approved', 'Includes 75 base units of WORK.');
  },
  revokeFunding: () => {
    document.querySelector('#heading').textContent = 'Funding Cells';
    document.querySelector('#order').textContent = 'Connected account';
    document.querySelector('#summary').textContent = 'The wallet no longer shares funding details.';
    window.fixture.show('Funding access removed');
  },
  messageProof: (label, address) => {
    document.querySelector('#heading').textContent = 'Verify wallet address';
    document.querySelector('#order').textContent = 'Workshop Supply sign-in';
    document.querySelector('#summary').textContent = label;
    window.fixture.show('Message signature verified', address);
  },
  show: (status, transaction = '') => {
    document.querySelector('#status').textContent = status;
    document.querySelector('#transaction').textContent = transaction;
  }
};
</script>"""
                case "/frame":
                    body = """<script>
let replied = false;
if (window.StemWallet) {
    StemWallet.onmessage = () => { replied = true; };
    StemWallet.postMessage(JSON.stringify({ id: 'frame', method: 'connect' }));
}
setTimeout(() => parent.postMessage(replied ? 'replied' : 'blocked', '*'), 250);
</script>"""
                case "/foreign":
                    body = "<script>parent.postMessage(window.StemWallet ? 'injected' : 'cross-origin', '*');</script>"
                case _:
                    self.send_error(404)
                    return
            data = body.encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=UTF-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    return Handler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="10.0.2.2", help="host name as seen from the Android device")
    parser.add_argument("--personal", type=int, required=True, help="port for the personal origin")
    parser.add_argument("--community", type=int, required=True, help="port for the community origin")
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    args = parser.parse_args()
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(args.cert, args.key)
    personal = f"https://{args.host}:{args.personal}"
    community = f"https://{args.host}:{args.community}"
    with ThreadingHTTPServer(("127.0.0.1", args.personal), handler(community)) as first, \
            ThreadingHTTPServer(("127.0.0.1", args.community), handler(personal)) as second:
        for server in [first, second]:
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        Thread(target=second.serve_forever, daemon=True).start()
        print(f"{personal} {community}", flush=True)
        first.serve_forever()


if __name__ == "__main__":
    main()
