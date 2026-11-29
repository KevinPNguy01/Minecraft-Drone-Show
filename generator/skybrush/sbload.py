"""Loads Skybrush Studio for Blender into a background Blender session without installing it.

Run Blender with --factory-startup so the user's own preferences are never touched.
"""
import importlib
import sys
from pathlib import Path

ADDON = Path(__file__).resolve().parents[2] / "shows" / "source" / "skybrush" / "addon" / "skybrush_studio"


def load():
    sys.path.insert(0, str(ADDON))
    module = importlib.import_module("ui_skybrush_studio")
    module.register()
    return module
