#!/usr/bin/env python3
"""Hermes command STT adapter for Deepgram's prerecorded Listen API."""

import argparse
import json
import mimetypes
import os
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener


LISTEN_URL = "https://api.deepgram.com/v1/listen"
MAX_RESPONSE_BYTES = 8 * 1024 * 1024
RETRYABLE_HTTP_CODES = frozenset({429, 500, 502, 503, 504})


class RejectRedirects(HTTPRedirectHandler):
    """Keep authorization and media on the configured Deepgram endpoint."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def detect_media_type(audio: Path, header: bytes) -> str:
    """Detect audio MIME type from magic bytes first, then filename extension."""
    if len(header) >= 12 and header[:4] == b"RIFF" and header[8:12] == b"WAVE":
        return "audio/wav"
    if header.startswith(b"OggS"):
        return "audio/ogg"
    if header.startswith(b"fLaC"):
        return "audio/flac"
    if header.startswith(b"ID3") or (len(header) >= 2 and header[0] == 0xFF and (header[1] & 0xE0) == 0xE0):
        return "audio/mpeg"
    if len(header) >= 12 and header[4:8] == b"ftyp":
        return "audio/mp4"
    if header.startswith(b"\x1a\x45\xdf\xa3"):
        return "audio/webm"
    return mimetypes.guess_type(audio.name)[0] or "application/octet-stream"


def _parse_transcript(raw: bytes) -> str:
    channels = json.loads(raw)["results"]["channels"]
    if not isinstance(channels, list) or not channels:
        raise ValueError("Invalid Deepgram channel data")
    transcripts = []
    for channel in channels:
        alternatives = channel["alternatives"]
        if not alternatives:
            continue
        text = alternatives[0]["transcript"]
        if not isinstance(text, str):
            raise ValueError("Invalid Deepgram transcript data")
        if text.strip():
            transcripts.append(text.strip())
    return "\n".join(transcripts)


def transcribe(
    audio: Path,
    key_file: Path,
    model: str,
    language: str,
    *,
    retries: int = 1,
    retry_delay: float = 1.0,
    timeout: float = 40.0,
    listen_url: str | None = None,
) -> str:
    if retries < 0:
        raise ValueError("retries must be non-negative")
    if timeout <= 0:
        raise ValueError("timeout must be positive")

    key = key_file.read_text(encoding="utf-8").strip()
    if not key or any(c.isspace() for c in key):
        raise ValueError("Deepgram key file is empty or invalid")

    query = urlencode({"model": model, "language": language, "smart_format": "true"})
    url = f"{listen_url or LISTEN_URL}?{query}"
    opener = build_opener(RejectRedirects())

    with audio.open("rb") as source:
        size = os.fstat(source.fileno()).st_size
        if size == 0:
            raise ValueError("The recording is empty")
        header = source.read(16)
        media_type = detect_media_type(audio, header)

        raw = b""
        for attempt in range(retries + 1):
            source.seek(0)
            request = Request(
                url,
                data=source,
                headers={
                    "Authorization": f"Token {key}",
                    "Content-Type": media_type,
                    "Content-Length": str(size),
                    "Accept": "application/json",
                },
                method="POST",
            )
            try:
                with opener.open(request, timeout=timeout) as response:
                    raw = response.read(MAX_RESPONSE_BYTES + 1)
                break
            except HTTPError as error:
                if error.code in RETRYABLE_HTTP_CODES and attempt < retries:
                    error.close()
                    if retry_delay > 0:
                        time.sleep(retry_delay * (attempt + 1))
                    continue
                raise
            except (URLError, TimeoutError):
                if attempt < retries:
                    if retry_delay > 0:
                        time.sleep(retry_delay * (attempt + 1))
                    continue
                raise

    if len(raw) > MAX_RESPONSE_BYTES:
        raise ValueError("Deepgram response exceeded the size limit")

    return _parse_transcript(raw)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--model", default="nova-3")
    parser.add_argument("--language", default="multi")
    parser.add_argument("--retries", type=int, default=1)
    parser.add_argument("--timeout", type=float, default=40.0)
    parser.add_argument("audio", type=Path)
    args = parser.parse_args(argv)

    try:
        text = transcribe(
            args.audio,
            args.key_file,
            args.model,
            args.language,
            retries=args.retries,
            timeout=args.timeout,
        )
    except HTTPError as error:
        code = error.code
        error.close()
        print(f"Deepgram returned HTTP {code}", file=sys.stderr)
        return 1
    except (URLError, TimeoutError):
        print("Deepgram request failed or timed out", file=sys.stderr)
        return 1
    except (OSError, KeyError, TypeError, ValueError):
        print("Deepgram STT could not read the audio, key file, or response", file=sys.stderr)
        return 1

    if not text:
        # Hermes's relay converts an "empty transcript" error to a successful blank segment.
        print("Deepgram: empty transcript", file=sys.stderr)
        return 2
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
