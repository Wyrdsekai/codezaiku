from typing import Optional
from pydantic import SecretStr

def auth(token: str) -> bool:
    return bool(token)

def connect(secret: Optional[str] = None, api_key: SecretStr = None, password: str = "hunter2hunter2"):
    pass

class Settings:
    api_key: SecretStr
    token: str = "abc123def456"
    email: str = "test@example.com"
