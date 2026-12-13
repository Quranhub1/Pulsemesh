#!/usr/bin/env python3
"""Unit tests for the UDP hop simulator."""

import struct
import sys
import os

# Add the tools directory to the path so we can import the simulator
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from udp_hop_simulator import (
    forward_packet,
    HEADER_FORMAT,
    HEADER_SIZE,
    TYPE_VOICE_FRAME,
    DEFAULT_MAX_VOICE_HOPS,
)


def make_packet(hop_count=0, max_hops=3, pkt_type=TYPE_VOICE_FRAME,
                sender=1, target=2, payload=b"hello"):
    """Build a raw MeshHeader packet."""
    header = struct.pack(HEADER_FORMAT, pkt_type, hop_count, max_hops, 0,
                         sender, target, len(payload))
    return header + payload


def test_forward_packet_increments_hop():
    """A valid packet should be forwarded with hopCount incremented."""
    raw = make_packet(hop_count=0, max_hops=3)
    ok, out, status = forward_packet(raw)
    assert ok is True
    assert "forwarded_hop_1" in status
    pkt_type, hop_count, max_hops, flags, sender, target, payload_len = (
        struct.unpack(HEADER_FORMAT, out[:HEADER_SIZE])
    )
    assert hop_count == 1
    assert payload_len == len(b"hello")
    assert out[HEADER_SIZE:] == b"hello"


def test_forward_packet_hop_limit_exceeded():
    """A packet at the hop limit should be rejected."""
    raw = make_packet(hop_count=3, max_hops=3)
    ok, out, status = forward_packet(raw)
    assert ok is False
    assert "hop_limit_exceeded" in status


def test_forward_packet_truncated_header():
    """A packet smaller than the header should be rejected."""
    ok, out, status = forward_packet(b"\x01\x02")
    assert ok is False
    assert status == "truncated_header"


def test_forward_packet_payload_length_mismatch():
    """A packet with wrong payload length should be rejected."""
    header = struct.pack(HEADER_FORMAT, TYPE_VOICE_FRAME, 0, 3, 0, 1, 2, 99)
    raw = header + b"short"
    ok, out, status = forward_packet(raw)
    assert ok is False
    assert status == "payload_length_mismatch"


def test_forward_packet_non_voice_not_capped_by_default():
    """Non-voice packets should use max_hops from header, not the voice cap."""
    raw = make_packet(hop_count=0, max_hops=10, pkt_type=0x01)  # PING
    ok, out, status = forward_packet(raw, max_voice_hops=3)
    assert ok is True
    pkt_type, hop_count, max_hops, flags, sender, target, payload_len = (
        struct.unpack(HEADER_FORMAT, out[:HEADER_SIZE])
    )
    assert hop_count == 1
    assert max_hops == 10


def test_forward_packet_voice_capped_by_voice_hops():
    """Voice packets should be capped by max_voice_hops even if header allows more."""
    raw = make_packet(hop_count=0, max_hops=10, pkt_type=TYPE_VOICE_FRAME)
    ok, out, status = forward_packet(raw, max_voice_hops=3)
    assert ok is True
    pkt_type, hop_count, max_hops, flags, sender, target, payload_len = (
        struct.unpack(HEADER_FORMAT, out[:HEADER_SIZE])
    )
    assert hop_count == 1


def test_forward_packet_voice_exceeds_voice_cap():
    """Voice packet at voice cap should be rejected even if header allows more."""
    raw = make_packet(hop_count=3, max_hops=10, pkt_type=TYPE_VOICE_FRAME)
    ok, out, status = forward_packet(raw, max_voice_hops=3)
    assert ok is False
    assert "hop_limit_exceeded" in status


def test_forward_packet_preserves_payload():
    """The payload should be preserved byte-for-byte."""
    payload = bytes(range(256))
    raw = make_packet(payload=payload)
    ok, out, status = forward_packet(raw)
    assert ok is True
    assert out[HEADER_SIZE:] == payload


def test_header_size_is_16():
    assert HEADER_SIZE == 16


if __name__ == "__main__":
    test_forward_packet_increments_hop()
    test_forward_packet_hop_limit_exceeded()
    test_forward_packet_truncated_header()
    test_forward_packet_payload_length_mismatch()
    test_forward_packet_non_voice_not_capped_by_default()
    test_forward_packet_voice_capped_by_voice_hops()
    test_forward_packet_voice_exceeds_voice_cap()
    test_forward_packet_preserves_payload()
    test_header_size_is_16()
    print("All udp_hop_simulator tests passed!")
