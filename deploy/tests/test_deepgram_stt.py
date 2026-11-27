"""Unit tests for deploy/deepgram-stt.py using a local loopback HTTP server."""
from __future__ import annotations

import importlib.util
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError

import pytest

SCRIPT_PATH = Path(__file__).resolve().parent.parent / "deepgram-stt.py"


def _load_module():
    spec = importlib.util.spec_from_file_location("deepgram_stt", SCRIPT_PATH)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


deepgram_stt = _load_module()


def _make_wav_bytes(pcm: bytes = b"\x10\x00\x20\x00") -> bytes:
    size = len(pcm)
    return (
        b"RIFF"
        + (36 + size).to_bytes(4, "little")
        + b"WAVEfmt "
        + (16).to_bytes(4, "little")
        + (1).to_bytes(2, "little")
        + (1).to_bytes(2, "little")
        + (16000).to_bytes(4, "little")
        + (32000).to_bytes(4, "little")
        + (2).to_bytes(2, "little")
        + (16).to_bytes(2, "little")
        + b"data"
        + size.to_bytes(4, "little")
        + pcm
    )


class _LoopbackServer:
    def __init__(self, handler_fn):
        self.requests: list[dict] = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                body = self.rfile.read(length) if length else b""
                outer.requests.append(
                    {
                        "path": self.path,
                        "auth": self.headers.get("Authorization"),
                        "content_type": self.headers.get("Content-Type"),
                        "body": body,
                    }
                )
                status, headers, payload = handler_fn(len(outer.requests), self.path, self.headers, body)
                self.send_response(status)
                for k, v in headers.items():
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, format, *args):
                return

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()

    @property
    def url(self) -> str:
        host, port = self._server.server_address
        return f"http://{host}:{port}/v1/listen"

    def close(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=2)


@pytest.fixture()
def key_file(tmp_path: Path) -> Path:
    path = tmp_path / "deepgram.key"
    path.write_text("dg_test_secret_token_999\n", encoding="utf-8")
    return path


def test_detect_media_type_prefers_magic_bytes(tmp_path: Path) -> None:
    wav_no_ext = tmp_path / "clip"
    wav_no_ext.write_bytes(_make_wav_bytes())
    assert deepgram_stt.detect_media_type(wav_no_ext, wav_no_ext.read_bytes()[:16]) == "audio/wav"

    ogg_file = tmp_path / "voice.bin"
    assert deepgram_stt.detect_media_type(ogg_file, b"OggS\x00\x02\x00\x00") == "audio/ogg"
    assert deepgram_stt.detect_media_type(tmp_path / "a.bin", b"fLaC\x00\x00") == "audio/flac"
    assert deepgram_stt.detect_media_type(tmp_path / "a.bin", b"ID3\x04\x00") == "audio/mpeg"
    assert deepgram_stt.detect_media_type(tmp_path / "a.bin", b"\x00\x00\x00\x20ftypM4A ") == "audio/mp4"
    assert deepgram_stt.detect_media_type(tmp_path / "a.bin", b"\x1a\x45\xdf\xa3\x9f") == "audio/webm"


def test_transcribe_success_sends_auth_and_detected_wav_mime(tmp_path: Path, key_file: Path) -> None:
    audio = tmp_path / "upload_without_extension"
    wav_payload = _make_wav_bytes(b"\x01\x02\x03\x04")
    audio.write_bytes(wav_payload)

    def handle(_attempt, _path, _headers, _body):
        payload = json.dumps(
            {"results": {"channels": [{"alternatives": [{"transcript": "  Hello world  "}]}]}}
        ).encode("utf-8")
        return 200, {"Content-Type": "application/json"}, payload

    server = _LoopbackServer(handle)
    try:
        text = deepgram_stt.transcribe(
            audio,
            key_file,
            "nova-3",
            "multi",
            retries=0,
            listen_url=server.url,
        )
        assert text == "Hello world"
        assert len(server.requests) == 1
        req = server.requests[0]
        assert req["auth"] == "Token dg_test_secret_token_999"
        assert req["content_type"] == "audio/wav"
        assert req["body"] == wav_payload
        assert "model=nova-3" in req["path"]
        assert "language=multi" in req["path"]
        assert "smart_format=true" in req["path"]
    finally:
        server.close()


def test_transcribe_retries_on_503_and_rewinds_audio_stream(tmp_path: Path, key_file: Path) -> None:
    audio = tmp_path / "clip.wav"
    wav_payload = _make_wav_bytes(b"\x34\x12\x78\x56")
    audio.write_bytes(wav_payload)

    def handle(attempt, _path, _headers, _body):
        if attempt == 1:
            return 503, {"Content-Type": "text/plain"}, b"Service Unavailable"
        payload = json.dumps(
            {"results": {"channels": [{"alternatives": [{"transcript": "Recovered ok"}]}]}}
        ).encode("utf-8")
        return 200, {"Content-Type": "application/json"}, payload

    server = _LoopbackServer(handle)
    try:
        text = deepgram_stt.transcribe(
            audio,
            key_file,
            "nova-3",
            "multi",
            retries=1,
            retry_delay=0.0,
            listen_url=server.url,
        )
        assert text == "Recovered ok"
        assert len(server.requests) == 2
        assert server.requests[0]["body"] == wav_payload
        assert server.requests[1]["body"] == wav_payload
    finally:
        server.close()


def test_transcribe_does_not_retry_401_and_never_leaks_secret(
    tmp_path: Path, key_file: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    audio = tmp_path / "clip.wav"
    audio.write_bytes(_make_wav_bytes())

    def handle(_attempt, _path, _headers, _body):
        return 401, {"Content-Type": "text/plain"}, b"Unauthorized"

    server = _LoopbackServer(handle)
    try:
        monkeypatch.setattr(deepgram_stt, "LISTEN_URL", server.url)
        exit_code = deepgram_stt.main(["--key-file", str(key_file), "--retries", "2", str(audio)])
        captured = capsys.readouterr()
        assert exit_code == 1
        assert len(server.requests) == 1
        assert "HTTP 401" in captured.err
        assert "dg_test_secret_token_999" not in captured.err
        assert "dg_test_secret_token_999" not in captured.out
    finally:
        server.close()


def test_transcribe_rejects_redirects(tmp_path: Path, key_file: Path) -> None:
    audio = tmp_path / "clip.wav"
    audio.write_bytes(_make_wav_bytes())

    def handle(_attempt, _path, _headers, _body):
        return 302, {"Location": "http://127.0.0.1:9/evil"}, b""

    server = _LoopbackServer(handle)
    try:
        with pytest.raises(HTTPError) as exc_info:
            deepgram_stt.transcribe(
                audio,
                key_file,
                "nova-3",
                "multi",
                retries=1,
                retry_delay=0.0,
                listen_url=server.url,
            )
        assert exc_info.value.code == 302
        exc_info.value.close()
        assert len(server.requests) == 1
    finally:
        server.close()


def test_http_error_closed_on_retry_and_in_main(
    tmp_path: Path, key_file: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    audio = tmp_path / "clip.wav"
    audio.write_bytes(_make_wav_bytes())
    closed_codes: list[int] = []
    orig_close = HTTPError.close

    def tracking_close(self: HTTPError) -> None:
        closed_codes.append(self.code)
        orig_close(self)

    monkeypatch.setattr(HTTPError, "close", tracking_close)

    def handle(attempt, _path, _headers, _body):
        if attempt == 1:
            return 503, {"Content-Type": "text/plain"}, b"Service Unavailable"
        return 401, {"Content-Type": "text/plain"}, b"Unauthorized"

    server = _LoopbackServer(handle)
    try:
        monkeypatch.setattr(deepgram_stt, "LISTEN_URL", server.url)
        rc = deepgram_stt.main(["--key-file", str(key_file), "--retries", "1", str(audio)])
        assert rc == 1
        assert closed_codes == [503, 401]
    finally:
        server.close()


def test_main_returns_exit_2_on_empty_transcript(
    tmp_path: Path, key_file: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    audio = tmp_path / "silence.wav"
    audio.write_bytes(_make_wav_bytes(b"\x00\x00\x00\x00"))

    def handle(_attempt, _path, _headers, _body):
        payload = json.dumps(
            {"results": {"channels": [{"alternatives": [{"transcript": "   "}]}]}}
        ).encode("utf-8")
        return 200, {"Content-Type": "application/json"}, payload

    server = _LoopbackServer(handle)
    try:
        monkeypatch.setattr(deepgram_stt, "LISTEN_URL", server.url)
        code = deepgram_stt.main(["--key-file", str(key_file), "--retries", "0", str(audio)])
        captured = capsys.readouterr()
        assert code == 2
        assert "empty transcript" in captured.err
        assert captured.out == ""
    finally:
        server.close()


def test_transcribe_rejects_empty_audio_and_invalid_key(tmp_path: Path) -> None:
    empty_audio = tmp_path / "empty.wav"
    empty_audio.write_bytes(b"")
    bad_key = tmp_path / "bad.key"
    bad_key.write_text("token with spaces\n", encoding="utf-8")
    good_key = tmp_path / "good.key"
    good_key.write_text("valid_key\n", encoding="utf-8")

    with pytest.raises(ValueError, match="empty or invalid"):
        deepgram_stt.transcribe(empty_audio, bad_key, "nova-3", "multi", retries=0)

    with pytest.raises(ValueError, match="empty"):
        deepgram_stt.transcribe(empty_audio, good_key, "nova-3", "multi", retries=0)
