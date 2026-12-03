#!/usr/bin/env python3
"""
Zero-dependency local captive portal simulator for testing PortalRelay's
probe -> redirect -> cookie -> form POST -> 204 validation lifecycle.

Usage:
    python3 tools/spike/local_captive_portal.py --port 8080
"""

import argparse
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs

AUTHORIZED_IPS: set[str] = set()


class CaptivePortalHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        client_ip = self.client_address[0]
        if self.path == "/generate_204":
            if client_ip in AUTHORIZED_IPS:
                self.send_response(204)
                self.end_headers()
            else:
                self.send_response(302)
                self.send_header("Location", "/portal/terms")
                self.end_headers()
            return

        if self.path.startswith("/portal/terms"):
            body = (
                "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                "<title>Test Guest Wi-Fi</title></head><body style='font-family:sans-serif;padding:24px'>"
                "<h2>Test Guest Wi-Fi Agreement</h2>"
                f"<p>Client IP seen by gateway: <b>{client_ip}</b></p>"
                "<form method='POST' action='/portal/accept'>"
                "<label><input type='checkbox' name='agree' value='1' required> I agree to the guest terms</label><br><br>"
                "<button type='submit' style='padding:12px 24px;font-size:16px'>Accept &amp; Connect</button>"
                "</form></body></html>"
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Set-Cookie", "portal_sid=test123; Path=/")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return

        if self.path == "/portal/reset":
            AUTHORIZED_IPS.discard(client_ip)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(f"Reset authorization for {client_ip}\n".encode("utf-8"))
            return

        self.send_response(404)
        self.end_headers()

    def do_POST(self):
        client_ip = self.client_address[0]
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8", errors="replace")
        form = parse_qs(raw)
        cookie = self.headers.get("Cookie", "")

        if self.path == "/portal/accept" and form.get("agree") == ["1"] and "portal_sid=test123" in cookie:
            AUTHORIZED_IPS.add(client_ip)
            body = f"<html><body><h2>Connected!</h2><p>Authorized IP: {client_ip}</p></body></html>".encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(400)
            self.end_headers()
            self.wfile.write(b"Missing agreement checkbox or session cookie.\n")


def main():
    parser = argparse.ArgumentParser(description="Local captive portal test simulator")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    httpd = HTTPServer((args.host, args.port), CaptivePortalHandler)
    print(f"Captive portal simulator listening on http://{args.host}:{args.port}")
    print("  Probe:  /generate_204")
    print("  Portal: /portal/terms")
    print("  Reset:  /portal/reset")
    httpd.serve_forever()


if __name__ == "__main__":
    main()
