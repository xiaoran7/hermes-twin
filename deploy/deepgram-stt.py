#!/usr/bin/env python3
"""Hermes command STT adapter for Deepgram's prerecorded Listen API."""

import argparse
import json
import mimetypes
import os
import sys
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener


LISTEN_URL = "https://api.deepgram.com/v1/listen"
MAX_RESPONSE_BYTES = 8 * 1024 * 1024


class RejectRedirects(HTTPRedirectHandler):
    """Keep authorization and media on the configured Deepgram endpoint."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def transcribe(audio: Path, key_file: Path, model: str, language: str) -> str:
    key = key_file.read_text(encoding="utf-8").strip()
    if not key or any(c.isspace() for c in key):
        raise ValueError("Deepgram key file is empty or invalid")

    query = urlencode({"model": model, "language": language, "smart_format": "true"})
    media_type = mimetypes.guess_type(audio.name)[0] or "application/octet-stream"
    with audio.open("rb") as source:
        size = os.fstat(source.fileno()).st_size
        if size == 0:
            raise ValueError("The recording is empty")
        request = Request(
            f"{LISTEN_URL}?{query}",
            data=source,
            headers={
                "Authorization": f"Token {key}",
                "Content-Type": media_type,
                "Content-Length": str(size),
                "Accept": "application/json",
            },
            method="POST",
        )
        with build_opener(RejectRedirects()).open(request, timeout=40) as response:
            raw = response.read(MAX_RESPONSE_BYTES + 1)
    if len(raw) > MAX_RESPONSE_BYTES:
        raise ValueError("Deepgram response exceeded the size limit")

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


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--model", default="nova-3")
    parser.add_argument("--language", default="multi")
    parser.add_argument("audio", type=Path)
    args = parser.parse_args()

    try:
        text = transcribe(args.audio, args.key_file, args.model, args.language)
    except HTTPError as error:
        print(f"Deepgram returned HTTP {error.code}", file=sys.stderr)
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
