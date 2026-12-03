"""Python side of the shared Java Fernet compatibility vectors."""
import base64
import json
from pathlib import Path

from cryptography.fernet import Fernet


def test_java_fernet_vectors_match_python():
    vectors = json.loads((Path(__file__).parent / "fixtures" / "medialib" / "secrets.json").read_text())
    fernet = Fernet(base64.urlsafe_b64encode(bytes(range(32))))
    for vector in vectors:
        assert fernet.decrypt(vector["encrypted"].encode()).decode() == vector["plain"]
