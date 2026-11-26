import json
from pathlib import Path

import pytest
from cryptography.hazmat.primitives.serialization import load_der_private_key

from phone_twin import crypto


def test_round_trip_both_ways():
    phone_enc, phone_sig, gw_enc, gw_sig = (crypto.generate_key() for _ in range(4))
    topic = crypto.new_topic()
    env = crypto.seal(b"hello twin", topic, crypto.G2P, phone_enc.public_key(), gw_sig)
    opened = crypto.open_envelope(
        crypto.Envelope.from_json(env.to_json()),
        topic,
        crypto.G2P,
        phone_enc,
        gw_sig.public_key(),
    )
    assert opened == b"hello twin"
    back = crypto.seal(b"reply from phone", topic, crypto.P2G, gw_enc.public_key(), phone_sig)
    assert crypto.open_envelope(back, topic, crypto.P2G, gw_enc, phone_sig.public_key()) == b"reply from phone"


def test_forgery_tampering_topic_and_direction_are_refused():
    phone_enc, gw_sig, impostor = (crypto.generate_key() for _ in range(3))
    topic = crypto.new_topic()
    env = crypto.seal(b"x", topic, crypto.G2P, phone_enc.public_key(), gw_sig)
    forged = crypto.seal(b"x", topic, crypto.G2P, phone_enc.public_key(), impostor)
    flipped_ct = env.ct[:-2] + ("A" if env.ct[-2] != "A" else "B") + env.ct[-1]
    for bad, on_topic, direction in [
        (forged, topic, crypto.G2P),
        (crypto.Envelope(env.v, env.epk, env.salt, env.iv, flipped_ct, env.sig), topic, crypto.G2P),
        (env, crypto.new_topic(), crypto.G2P),
        (env, topic, crypto.P2G),
        (crypto.Envelope(2, env.epk, env.salt, env.iv, env.ct, env.sig), topic, crypto.G2P),
    ]:
        with pytest.raises(crypto.Rejected):
            crypto.open_envelope(bad, on_topic, direction, phone_enc, gw_sig.public_key())


def test_bad_public_keys_are_refused():
    good = crypto.encode_public(crypto.generate_key().public_key())
    raw = bytearray(crypto.unb64(good))
    raw[64] ^= 1
    for bad in [crypto.b64(bytes(raw)), crypto.b64(bytes(33)), "!!!"]:
        with pytest.raises(crypto.Rejected):
            crypto.decode_public(bad)


def test_kyllene_push_crypto_vector_parity():
    """Verify byte-for-byte parity with Kyllene PushCrypto.kt using the repository's real G2P vector."""
    vector_path = (
        Path(__file__).resolve().parents[3]
        / "shared"
        / "core"
        / "src"
        / "jvmSharedTest"
        / "resources"
        / "push-vector-g2p.json"
    )
    assert vector_path.is_file(), f"Missing Kyllene test vector at {vector_path}"
    vector = json.loads(vector_path.read_text(encoding="utf-8"))
    phone_enc = load_der_private_key(crypto.unb64(vector["phone_enc_pkcs8"]), password=None)
    env = crypto.Envelope.from_json(json.dumps(vector["envelope"]))
    opened = crypto.open_envelope(
        env,
        vector["topic"],
        crypto.G2P,
        phone_enc,
        crypto.decode_public(vector["gateway_sig_pub"]),
    )
    assert opened.decode("utf-8") == vector["plaintext"]


def test_envelope_rejects_bool_version_bad_base64_and_bad_iv_salt_lengths():
    phone_enc, gw_sig = crypto.generate_key(), crypto.generate_key()
    topic = crypto.new_topic()
    good = crypto.seal(b"ok", topic, crypto.G2P, phone_enc.public_key(), gw_sig)

    # bool as version must be rejected (in Python isinstance(True, int) is True!)
    raw = json.loads(good.to_json())
    raw["v"] = True
    with pytest.raises(crypto.Rejected):
        crypto.Envelope.from_json(json.dumps(raw))

    # Strict base64 validation rejects whitespace and non-urlsafe characters
    for bad_b64 in ("abc def", "abc+def", "abc/def", "a"):
        with pytest.raises(crypto.Rejected):
            crypto.unb64(bad_b64)

    # Validly signed envelope with wrong iv (16 bytes instead of 12) or wrong salt (8 bytes instead of 16)
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec

    def signed_env(salt_bytes: bytes, iv_bytes: bytes) -> crypto.Envelope:
        epk = crypto.encode_public(crypto.generate_key().public_key())
        salt_b, iv_b, ct_b = crypto.b64(salt_bytes), crypto.b64(iv_bytes), crypto.b64(b"0" * 32)
        sig = gw_sig.sign(
            crypto._signed_bytes(crypto.G2P, topic, epk, salt_b, iv_b, ct_b),
            ec.ECDSA(hashes.SHA256()),
        )
        return crypto.Envelope(crypto.VERSION, epk, salt_b, iv_b, ct_b, crypto.b64(sig))

    with pytest.raises(crypto.Rejected, match="iv"):
        crypto.open_envelope(signed_env(b"s" * 16, b"i" * 16), topic, crypto.G2P, phone_enc, gw_sig.public_key())
    with pytest.raises(crypto.Rejected, match="salt"):
        crypto.open_envelope(signed_env(b"s" * 8, b"i" * 12), topic, crypto.G2P, phone_enc, gw_sig.public_key())
