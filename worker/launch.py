"""Manual single-process worker launcher; never bind an arbitrary public interface."""
import ipaddress
import os
from pathlib import Path

import uvicorn
from dotenv import load_dotenv


def bind_address(value):
    address = ipaddress.ip_address(value)
    if address != ipaddress.ip_address("127.0.0.1") and address not in ipaddress.ip_network("100.64.0.0/10"):
        raise ValueError("Set GHOSTLINE_BIND to 127.0.0.1 or this machine's Tailscale IPv4 address.")
    return str(address)


def main():
    load_dotenv(Path(__file__).with_name(".env"))
    token = os.getenv("API_TOKEN", "").strip()
    if not token or not all("!" <= c <= "~" for c in token) or len(token) > 1024:
        raise ValueError("Configure API_TOKEN before starting Ghostline.")
    address = bind_address(os.getenv("GHOSTLINE_BIND", "127.0.0.1"))
    uvicorn.run("main:app", host=address, port=8000, workers=1)


if __name__ == "__main__":
    main()
