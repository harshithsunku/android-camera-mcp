import struct

import pytest

from android_camera_mcp.protocol.framing import (
    FrameDecoder,
    FrameEncoder,
    FramingError,
    MessageKind,
)


def test_split_and_combined_reads():
    a = FrameEncoder.encode_json(b'{"a":1}')
    b = FrameEncoder.encode_jpeg(b"\xff\xd8jpeg")
    stream = a + b
    dec = FrameDecoder()
    out = []
    for i in range(len(stream)):  # one byte at a time
        dec.feed(stream[i : i + 1])
        frame = dec.decode_one()
        if frame:
            out.append(frame)
    assert out == [(MessageKind.JSON, b'{"a":1}'), (MessageKind.JPEG, b"\xff\xd8jpeg")]

    dec.feed(stream)  # both frames in one read
    assert dec.decode_one() == (MessageKind.JSON, b'{"a":1}')
    assert dec.decode_one() == (MessageKind.JPEG, b"\xff\xd8jpeg")
    assert dec.decode_one() is None
    assert dec.buffered == 0


def test_invalid_length_raises():
    dec = FrameDecoder(max_size=100)
    dec.feed(struct.pack(">I", 101) + b"\x01")
    with pytest.raises(FramingError):
        dec.decode_one()


def test_unknown_kind_raises():
    dec = FrameDecoder()
    dec.feed(struct.pack(">IB", 2, 0x7F) + b"x")
    with pytest.raises(FramingError):
        dec.decode_one()


def test_large_frame_followed_by_more_data_is_not_truncated():
    max_size = 1000
    big = FrameEncoder.encode_jpeg(b"\xff\xd8" + b"x" * (max_size - 3), max_size=max_size)
    nxt = FrameEncoder.encode_json(b"{}", max_size=max_size)
    dec = FrameDecoder(max_size=max_size)
    dec.feed(big + nxt)
    kind, content = dec.decode_one()
    assert kind == MessageKind.JPEG and len(content) == max_size - 1
    assert dec.decode_one() == (MessageKind.JSON, b"{}")
