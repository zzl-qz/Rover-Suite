#!/usr/bin/env python3
"""Example Python 3 external plugins (`py-tag` and `py-guard`) for Rover Gateway."""

from __future__ import annotations

from typing import Any, Dict, Optional

from rover_runner import RequestContext, RoverRunner, StopResponse, build_arg_parser

runner = RoverRunner()


@runner.plugin("py-tag")
def py_tag(ctx: RequestContext, conf: Any) -> None:
    """Injects request/response headers and optional URI rewrite."""
    cfg: Dict[str, Any] = conf if isinstance(conf, dict) else {}

    applied_req = False
    for key, val in (cfg.get("setHeaders") or {}).items():
        if isinstance(key, str) and isinstance(val, str):
            ctx.set_header(key, val)
            applied_req = True
    for key, val in (cfg.get("addHeaders") or {}).items():
        if isinstance(key, str) and isinstance(val, str):
            ctx.add_header(key, val)
            applied_req = True
    for name in cfg.get("removeHeaders") or []:
        if isinstance(name, str):
            ctx.remove_header(name)
            applied_req = True
    if isinstance(cfg.get("tag"), str):
        ctx.set_header("X-Py-Tag", cfg["tag"])
        applied_req = True
    if not applied_req:
        ctx.set_header("X-Ext-Runner", "python-runner")

    rewrite_uri = cfg.get("rewriteUri")
    if isinstance(rewrite_uri, str) and rewrite_uri:
        ctx.rewrite_uri(rewrite_uri)
    else:
        strip_prefix = cfg.get("stripPrefix")
        if isinstance(strip_prefix, str) and ctx.uri.startswith(strip_prefix):
            add_prefix = cfg.get("addPrefix") if isinstance(cfg.get("addPrefix"), str) else ""
            rewritten = add_prefix + ctx.uri[len(strip_prefix) :]
            ctx.rewrite_uri(rewritten or "/")

    applied_resp = False
    for key, val in (cfg.get("setRespHeaders") or {}).items():
        if isinstance(key, str) and isinstance(val, str):
            ctx.set_resp_header(key, val)
            applied_resp = True
    for key, val in (cfg.get("addRespHeaders") or {}).items():
        if isinstance(key, str) and isinstance(val, str):
            ctx.add_resp_header(key, val)
            applied_resp = True
    for name in cfg.get("removeRespHeaders") or []:
        if isinstance(name, str):
            ctx.remove_resp_header(name)
            applied_resp = True
    if not applied_resp:
        ctx.set_resp_header("X-Ext-Plugin-Lang", "python")


@runner.plugin("py-guard")
def py_guard(ctx: RequestContext, conf: Any) -> Optional[StopResponse]:
    """Blocks requests missing a configured token/header with HTTP 403 (or custom status)."""
    cfg: Dict[str, Any] = conf if isinstance(conf, dict) else {}
    header_name = cfg.get("header") if isinstance(cfg.get("header"), str) else "X-Api-Token"
    expected = cfg.get("token") if isinstance(cfg.get("token"), str) else cfg.get("expected")

    actual = ctx.header(header_name)
    if isinstance(expected, str):
        authorized = actual == expected
    else:
        authorized = actual is not None and actual.strip() != ""

    if authorized:
        ctx.set_header("X-Py-Guard", "passed")
        return None

    raw_status = cfg.get("status", 403)
    status = raw_status if isinstance(raw_status, int) and 100 <= raw_status <= 599 else 403
    content_type = (
        cfg["contentType"]
        if isinstance(cfg.get("contentType"), str) and cfg["contentType"].strip()
        else "application/json; charset=UTF-8"
    )
    body = (
        cfg["body"]
        if isinstance(cfg.get("body"), str)
        else (
            cfg["message"]
            if isinstance(cfg.get("message"), str)
            else '{"error":"forbidden by py-guard"}'
        )
    )
    headers: Dict[str, str] = {"X-Blocked-By": "py-guard"}
    if isinstance(cfg.get("headers"), dict):
        for key, val in cfg["headers"].items():
            if isinstance(key, str) and isinstance(val, str):
                headers[key] = val

    return ctx.stop(status=status, body=body, content_type=content_type, headers=headers)


def main() -> None:
    args = build_arg_parser().parse_args()
    runner.serve(args.socket)


if __name__ == "__main__":
    main()
