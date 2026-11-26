"""Hermes entry point: the plugin itself lives in the phone_twin package."""

if __package__:  # loaded by Hermes as a plugin package (pytest imports this file bare)
    from .phone_twin.plugin import register  # noqa: F401
