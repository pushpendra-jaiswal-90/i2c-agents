"""MCP access for agents. Every call goes through the gateway, which knows the agent by X-Agent-Id."""
import json
from contextlib import AsyncExitStack
from typing import Any

from mcp import Client
from mcp.client.streamable_http import streamable_http_client
from mcp.shared._httpx_utils import create_mcp_http_client
from mcp.shared.exceptions import MCPError

from .config import GATEWAY_URL


class ToolError(Exception):
    """A tool or the gateway said no. `code` is machine-readable (e.g. approval_required)."""

    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code, self.message = code, message


class Tools:
    """One MCP client per server, all through the gateway."""

    def __init__(self, agent_id: str, run_id: str, servers: list[str]):
        self.agent_id, self.run_id, self.servers = agent_id, run_id, servers
        self.clients: dict[str, Client] = {}
        self._stack = AsyncExitStack()

    async def __aenter__(self):
        for s in self.servers:
            http = await self._stack.enter_async_context(
                create_mcp_http_client(headers={"X-Agent-Id": self.agent_id, "X-Run-Id": self.run_id}))
            transport = streamable_http_client(f"{GATEWAY_URL}/mcp/{s}", http_client=http)
            self.clients[s] = await self._stack.enter_async_context(Client(transport))
        return self

    async def __aexit__(self, *exc):
        await self._stack.aclose()

    async def call(self, server: str, tool: str, args: dict[str, Any] | None = None) -> dict:
        try:
            r = await self.clients[server].call_tool(tool, args or {})
        except MCPError as e:
            # The gateway blocks with a JSON-RPC error whose message starts with the reason code.
            msg = str(e)
            code = msg.split(":", 1)[0].strip() if ":" in msg else "mcp_error"
            raise ToolError(code, msg) from e
        if r.is_error:
            text = "".join(getattr(b, "text", "") for b in r.content)
            try:
                err = json.loads(text)
                raise ToolError(err.get("error", "tool_error"), err.get("message", text))
            except (json.JSONDecodeError, AttributeError):
                raise ToolError("tool_error", text)
        return r.structured_content or {}
