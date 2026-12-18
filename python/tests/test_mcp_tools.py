import json
import types

import pytest
from mcp.shared.exceptions import MCPError

from i2c.mcp_tools import ToolError, Tools


def test_tool_error_exposes_code_and_message():
    e = ToolError("approval_required", "amount above threshold")
    assert e.code == "approval_required"
    assert e.message == "amount above threshold"
    assert "approval_required" in str(e)
    assert "amount above threshold" in str(e)


def test_tool_error_is_an_exception():
    try:
        raise ToolError("x", "y")
    except Exception as e:
        assert isinstance(e, ToolError)


class FakeClient:
    """Minimal stand-in for mcp.Client that records the last call and returns a canned response."""

    def __init__(self, result=None, raises: Exception | None = None):
        self.result = result
        self.raises = raises
        self.calls: list[tuple[str, dict]] = []

    async def call_tool(self, tool, args):
        self.calls.append((tool, args))
        if self.raises is not None:
            raise self.raises
        return self.result


def _tools_with(server: str, client: FakeClient) -> Tools:
    t = Tools("cash-application", "run-test", [server])
    t.clients[server] = client  # bypass __aenter__ / real HTTP wiring
    return t


def _result(*, is_error: bool, structured=None, text: str | None = None):
    content = [types.SimpleNamespace(text=text)] if text is not None else []
    return types.SimpleNamespace(is_error=is_error, structured_content=structured, content=content)


@pytest.mark.anyio
async def test_call_returns_structured_content_on_success():
    client = FakeClient(result=_result(is_error=False, structured={"items": [1, 2]}))
    tools = _tools_with("erp-ar", client)
    out = await tools.call("erp-ar", "get_open_items", {"customer_id": "RTL-001"})
    assert out == {"items": [1, 2]}
    assert client.calls == [("get_open_items", {"customer_id": "RTL-001"})]


@pytest.mark.anyio
async def test_call_defaults_args_to_empty_dict():
    client = FakeClient(result=_result(is_error=False, structured={"ok": True}))
    tools = _tools_with("bank-remittance", client)
    await tools.call("bank-remittance", "get_bank_items")
    assert client.calls == [("get_bank_items", {})]


@pytest.mark.anyio
async def test_call_returns_empty_dict_when_structured_content_missing():
    client = FakeClient(result=_result(is_error=False, structured=None))
    tools = _tools_with("erp-ar", client)
    assert await tools.call("erp-ar", "noop") == {}


@pytest.mark.anyio
async def test_call_translates_mcp_error_and_extracts_code_prefix():
    client = FakeClient(raises=MCPError(code=-32000, message="approval_required: amount above threshold"))
    tools = _tools_with("erp-ar", client)
    with pytest.raises(ToolError) as ei:
        await tools.call("erp-ar", "post_application", {})
    assert ei.value.code == "approval_required"
    assert "amount above threshold" in ei.value.message


@pytest.mark.anyio
async def test_call_translates_mcp_error_without_colon_as_generic_code():
    client = FakeClient(raises=MCPError(code=-32000, message="connection reset"))
    tools = _tools_with("scoring", client)
    with pytest.raises(ToolError) as ei:
        await tools.call("scoring", "match_payment", {})
    assert ei.value.code == "mcp_error"


@pytest.mark.anyio
async def test_call_parses_json_tool_error_body():
    payload = json.dumps({"error": "unknown_invoice", "message": "INV-00001 not found"})
    client = FakeClient(result=_result(is_error=True, text=payload))
    tools = _tools_with("erp-ar", client)
    with pytest.raises(ToolError) as ei:
        await tools.call("erp-ar", "get_open_items", {})
    assert ei.value.code == "unknown_invoice"
    assert ei.value.message == "INV-00001 not found"


@pytest.mark.anyio
async def test_call_wraps_non_json_tool_error_as_generic_code():
    client = FakeClient(result=_result(is_error=True, text="boom"))
    tools = _tools_with("erp-ar", client)
    with pytest.raises(ToolError) as ei:
        await tools.call("erp-ar", "get_open_items", {})
    assert ei.value.code == "tool_error"
    assert ei.value.message == "boom"


@pytest.fixture
def anyio_backend():
    return "asyncio"
