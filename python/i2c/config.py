import os

DATABASE_URL = os.environ.get("DATABASE_URL", "postgresql://i2c:i2c@localhost:5432/i2c")
GATEWAY_URL = os.environ.get("GATEWAY_URL", "http://localhost:8080")
DATA_DIR = os.environ.get("DATA_DIR", "./data")
AGENT_ID = "cash-application"
# Code decides; these are the agent's own thresholds. The money threshold lives in the gateway.
MIN_CONFIDENCE_TO_POST = 0.90
AUTO_POST_TYPES = {"clean", "short_pay", "partial"}
LLM_MODEL = os.environ.get("LLM_MODEL", "claude-opus-5-5")
