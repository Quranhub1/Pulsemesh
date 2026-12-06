#!/usr/bin/env python3
"""UDP hop simulator for the Pulsemesh 16-byte MeshHeader protocol."""

import argparse
import socket
import struct
from typing import Tuple

# Must remain byte-for-byte compatible with MeshHeader in MeshProtocol.kt:
# type, hopCount, maxHops, flags, senderShortId, targetShortId, payloadLength
HEADER_FORMAT = "!BBBBiii"
HEADER_SIZE = struct.calcsize(HEADER_FORMAT)
TYPE_VOICE_FRAME = 0x03
DEFAULT_MAX_VOICE_HOPS = 3
MAX_UDP_PAYLOAD = 65_507


def forward_packet(
    raw: bytes,
    max_voice_hops: int = DEFAULT_MAX_VOICE_HOPS,
) -> Tuple[bool, bytes, str]:
    """Increment hopCount and enforce the voice hop cap.

    The payload length in the header must exactly match the bytes following
    the header. Invalid packets are rejected instead of being forwarded.
    """
    if len(raw) < HEADER_SIZE:
        return False, raw, "truncated_header"

    try:
        pkt_type, hop_count, max_hops, flags, sender, target, payload_len = (
            struct.unpack(HEADER_FORMAT, raw[:HEADER_SIZE])
        )
    except struct.error:
        return False, raw, "invalid_header"

    actual_payload_len = len(raw) - HEADER_SIZE
    if payload_len < 0 or payload_len != actual_payload_len:
        return False, raw, "payload_length_mismatch"

    if not 0 <= max_voice_hops <= 255:
        return False, raw, "invalid_voice_hop_cap"

    effective_max = (
        min(max_hops, max_voice_hops)
        if pkt_type == TYPE_VOICE_FRAME
        else max_hops
    )
    next_hop = hop_count + 1

    if next_hop > effective_max:
        return False, raw, f"hop_limit_exceeded ({next_hop} > {effective_max})"

    updated_header = struct.pack(
        HEADER_FORMAT,
        pkt_type,
        next_hop,
        max_hops,
        flags,
        sender,
        target,
        payload_len,
    )
    return True, updated_header + raw[HEADER_SIZE:], f"forwarded_hop_{next_hop}"


def run_udp_relay(
    listen_host: str = "0.0.0.0",
    listen_port: int = 48111,
    next_host: str = "127.0.0.1",
    next_port: int = 48121,
    max_voice_hops: int = DEFAULT_MAX_VOICE_HOPS,
) -> None:
    if not 1 <= listen_port <= 65535 or not 1 <= next_port <= 65535:
        raise ValueError("UDP ports must be between 1 and 65535")

    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind((listen_host, listen_port))
        print(
            f"UDP hop simulator listening on {listen_host}:{listen_port} "
            f"-> {next_host}:{next_port}"
        )

        while True:
            data, addr = sock.recvfrom(MAX_UDP_PAYLOAD)
            ok, out_bytes, status = forward_packet(data, max_voice_hops)
            print(f"from={addr} status={status} bytes={len(out_bytes)}")
            if ok:
                sock.sendto(out_bytes, (next_host, next_port))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--listen-host", default="0.0.0.0")
    parser.add_argument("--listen-port", type=int, default=48111)
    parser.add_argument("--next-host", default="127.0.0.1")
    parser.add_argument("--next-port", type=int, default=48121)
    parser.add_argument("--max-voice-hops", type=int, default=DEFAULT_MAX_VOICE_HOPS)
    args = parser.parse_args()

    run_udp_relay(
        listen_host=args.listen_host,
        listen_port=args.listen_port,
        next_host=args.next_host,
        next_port=args.next_port,
        max_voice_hops=args.max_voice_hops,
    )


if __name__ == "__main__":
    main()
