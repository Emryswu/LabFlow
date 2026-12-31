"""高含金量自定义装饰器（支持 sync/async + ParamSpec 完整保留类型提示）.

包含：
1. `@require_roles(*roles)`：RBAC 角色权限守卫，越权即刻记录审计拒绝事件并抛出结构化 RoleForbiddenError；
2. `@audit_action(action_name, ...)`：对齐 LabFlow 操作审计模块，自动记录操作人、角色、目标、耗时与结果；
3. `@retry_with_jitter(max_attempts=3, base_delay_ms=50)`：指数退避 + 随机抖动重试（呼应 LabFlow Redis 抢锁与出站重试防惊群思想）。
"""

from __future__ import annotations

import asyncio
import inspect
import random
import time
from collections.abc import Awaitable, Callable
from contextlib import contextmanager
from contextvars import ContextVar
from datetime import datetime, timezone
from functools import wraps
from typing import Any, Iterator, ParamSpec, TypeVar, overload

from labflow_ai_copilot.schemas import ActorContext, AuditRecord, UserRole

P = ParamSpec("P")
R = TypeVar("R")

_AUDIT_SINK_VAR: ContextVar[list[AuditRecord] | None] = ContextVar(
    "labflow_audit_sink", default=None
)


class RoleForbiddenError(PermissionError):
    """结构化角色越权异常（映射 FastAPI HTTP 403）."""

    def __init__(
        self,
        *,
        actor: ActorContext,
        allowed_roles: tuple[UserRole, ...],
        action: str,
    ) -> None:
        allowed_str = ", ".join(role.value for role in allowed_roles)
        self.code = "ROLE_FORBIDDEN"
        self.actor = actor
        self.allowed_roles = allowed_roles
        self.action = action
        self.message = (
            f"角色 {actor.role.value} 无权执行 {action}（仅允许: {allowed_str}）"
        )
        super().__init__(self.message)


@contextmanager
def audit_session(
    sink: list[AuditRecord] | None = None,
) -> Iterator[list[AuditRecord]]:
    """开启协程/线程隔离的操作审计收集会话."""
    records: list[AuditRecord] = sink if sink is not None else []
    token = _AUDIT_SINK_VAR.set(records)
    try:
        yield records
    finally:
        _AUDIT_SINK_VAR.reset(token)


def current_audit_records() -> list[AuditRecord]:
    """获取当前协程审计收集器中的只读副本."""
    sink = _AUDIT_SINK_VAR.get()
    return list(sink) if sink is not None else []


def emit_audit_record(record: AuditRecord) -> None:
    """将审计记录写入当前上下文收集器（若未开启会话则安全 no-op）."""
    sink = _AUDIT_SINK_VAR.get()
    if sink is not None:
        sink.append(record)


def _extract_actor(
    func: Callable[..., Any], args: tuple[Any, ...], kwargs: dict[str, Any]
) -> ActorContext:
    """从函数参数（支持显式 `actor`、任意 `ActorContext` 实例或 LangGraph `state["actor"]`）提取操作人."""
    actor = kwargs.get("actor")
    if isinstance(actor, ActorContext):
        return actor

    for arg in args:
        if isinstance(arg, ActorContext):
            return arg
        if isinstance(arg, dict) and isinstance(arg.get("actor"), ActorContext):
            return arg["actor"]

    for val in kwargs.values():
        if isinstance(val, ActorContext):
            return val
        if isinstance(val, dict) and isinstance(val.get("actor"), ActorContext):
            return val["actor"]

    raise ValueError(
        f"函数 {func.__qualname__} 被 @require_roles/@audit_action 修饰，但调用时未传入 ActorContext"
    )


def _extract_now(args: tuple[Any, ...], kwargs: dict[str, Any]) -> datetime:
    """优先提取显式传入的 `now`，保证确定性测试重放."""
    if isinstance(kwargs.get("now"), datetime):
        dt = kwargs["now"]
        return dt if dt.tzinfo is not None else dt.replace(tzinfo=timezone.utc)
    for arg in args:
        if isinstance(arg, dict) and isinstance(arg.get("now"), datetime):
            dt = arg["now"]
            return dt if dt.tzinfo is not None else dt.replace(tzinfo=timezone.utc)
    return datetime.now(timezone.utc)


def _extract_target_id(
    func: Callable[..., Any],
    args: tuple[Any, ...],
    kwargs: dict[str, Any],
    target_id_arg: str | None,
) -> str | None:
    if target_id_arg is None:
        return None
    if target_id_arg in kwargs and kwargs[target_id_arg] is not None:
        return str(kwargs[target_id_arg])
    try:
        bound = inspect.signature(func).bind_partial(*args, **kwargs)
        val = bound.arguments.get(target_id_arg)
        if val is not None:
            return str(val)
    except TypeError:
        pass
    for arg in args:
        if isinstance(arg, dict) and arg.get(target_id_arg) is not None:
            return str(arg[target_id_arg])
    return None


def require_roles(
    *roles: UserRole,
    action_name: str | None = None,
) -> Callable[[Callable[P, R]], Callable[P, R]]:
    """RBAC 角色守卫装饰器（支持 sync 与 async，完整保留 ParamSpec 签名）."""
    allowed = tuple(roles)
    if not allowed:
        raise ValueError("require_roles 至少需要声明一个允许的 UserRole")

    def decorator(func: Callable[P, R]) -> Callable[P, R]:
        resolved_action = action_name or func.__name__.upper()

        def _check(args: tuple[Any, ...], kwargs: dict[str, Any]) -> None:
            actor = _extract_actor(func, args, kwargs)
            if actor.role not in allowed:
                err = RoleForbiddenError(
                    actor=actor, allowed_roles=allowed, action=resolved_action
                )
                emit_audit_record(
                    AuditRecord(
                        actor_id=actor.user_id,
                        actor_role=actor.role,
                        action=f"FORBIDDEN_{resolved_action}",
                        target_type="RBAC_GUARD",
                        target_id=resolved_action,
                        outcome="FORBIDDEN",
                        duration_ms=0.0,
                        detail=err.message,
                        recorded_at=_extract_now(args, kwargs),
                    )
                )
                raise err

        if inspect.iscoroutinefunction(func):

            @wraps(func)
            async def async_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
                _check(args, kwargs)
                return await func(*args, **kwargs)

            return async_wrapper  # type: ignore[return-value]

        @wraps(func)
        def sync_wrapper(*args: P.args, **kwargs: P.kwargs) -> R:
            _check(args, kwargs)
            return func(*args, **kwargs)

        return sync_wrapper

    return decorator


def audit_action(
    action_name: str,
    *,
    target_type: str = "COPILOT",
    target_id_arg: str | None = None,
) -> Callable[[Callable[P, R]], Callable[P, R]]:
    """操作审计装饰器：自动记录 actor_id、role、action、target、duration_ms 与执行结果."""

    def decorator(func: Callable[P, R]) -> Callable[P, R]:
        if inspect.iscoroutinefunction(func):

            @wraps(func)
            async def async_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
                actor = _extract_actor(func, args, kwargs)
                target_id = _extract_target_id(func, args, kwargs, target_id_arg)
                started = time.perf_counter()
                outcome = "SUCCESS"
                detail = f"执行 {action_name} 完成"
                try:
                    return await func(*args, **kwargs)
                except Exception as exc:
                    outcome = (
                        "FORBIDDEN" if isinstance(exc, RoleForbiddenError) else "ERROR"
                    )
                    detail = f"{type(exc).__name__}: {exc}"
                    raise
                finally:
                    elapsed_ms = round((time.perf_counter() - started) * 1000.0, 3)
                    emit_audit_record(
                        AuditRecord(
                            actor_id=actor.user_id,
                            actor_role=actor.role,
                            action=action_name,
                            target_type=target_type,
                            target_id=target_id,
                            outcome=outcome,
                            duration_ms=elapsed_ms,
                            detail=detail,
                            recorded_at=_extract_now(args, kwargs),
                        )
                    )

            return async_wrapper  # type: ignore[return-value]

        @wraps(func)
        def sync_wrapper(*args: P.args, **kwargs: P.kwargs) -> R:
            actor = _extract_actor(func, args, kwargs)
            target_id = _extract_target_id(func, args, kwargs, target_id_arg)
            started = time.perf_counter()
            outcome = "SUCCESS"
            detail = f"执行 {action_name} 完成"
            try:
                return func(*args, **kwargs)
            except Exception as exc:
                outcome = (
                    "FORBIDDEN" if isinstance(exc, RoleForbiddenError) else "ERROR"
                )
                detail = f"{type(exc).__name__}: {exc}"
                raise
            finally:
                elapsed_ms = round((time.perf_counter() - started) * 1000.0, 3)
                emit_audit_record(
                    AuditRecord(
                        actor_id=actor.user_id,
                        actor_role=actor.role,
                        action=action_name,
                        target_type=target_type,
                        target_id=target_id,
                        outcome=outcome,
                        duration_ms=elapsed_ms,
                        detail=detail,
                        recorded_at=_extract_now(args, kwargs),
                    )
                )

        return sync_wrapper

    return decorator


@overload
def retry_with_jitter(
    func: Callable[P, Awaitable[R]],
) -> Callable[P, Awaitable[R]]: ...


@overload
def retry_with_jitter(
    func: None = None,
    *,
    max_attempts: int = 3,
    base_delay_ms: float = 50.0,
    max_delay_ms: float = 2000.0,
    retry_on: tuple[type[BaseException], ...] = (Exception,),
    rng: random.Random | None = None,
) -> Callable[[Callable[P, R]], Callable[P, R]]: ...


def retry_with_jitter(
    func: Callable[P, Any] | None = None,
    *,
    max_attempts: int = 3,
    base_delay_ms: float = 50.0,
    max_delay_ms: float = 2000.0,
    retry_on: tuple[type[BaseException], ...] = (Exception,),
    rng: random.Random | None = None,
) -> Any:
    """指数退避 + Full Jitter 重试装饰器（支持 sync 与 async，缓解并发惊群）."""
    if max_attempts < 1:
        raise ValueError("max_attempts 必须 >= 1")
    randomizer = rng or random.Random()

    def _compute_sleep_seconds(attempt: int) -> float:
        exp_ms = min(max_delay_ms, base_delay_ms * (2 ** (attempt - 1)))
        # Equal/Full jitter 混合：至少 50% 退避 + 50% 随机抖动，既保底退避又打散惊群
        jittered_ms = exp_ms * (0.5 + 0.5 * randomizer.random())
        return jittered_ms / 1000.0

    def decorator(target: Callable[P, R]) -> Callable[P, R]:
        if inspect.iscoroutinefunction(target):

            @wraps(target)
            async def async_wrapper(*args: P.args, **kwargs: P.kwargs) -> Any:
                last_exc: BaseException | None = None
                for attempt in range(1, max_attempts + 1):
                    try:
                        return await target(*args, **kwargs)
                    except retry_on as exc:
                        last_exc = exc
                        if attempt >= max_attempts:
                            raise
                        await asyncio.sleep(_compute_sleep_seconds(attempt))
                assert last_exc is not None
                raise last_exc

            return async_wrapper  # type: ignore[return-value]

        @wraps(target)
        def sync_wrapper(*args: P.args, **kwargs: P.kwargs) -> R:
            last_exc: BaseException | None = None
            for attempt in range(1, max_attempts + 1):
                try:
                    return target(*args, **kwargs)
                except retry_on as exc:
                    last_exc = exc
                    if attempt >= max_attempts:
                        raise
                    time.sleep(_compute_sleep_seconds(attempt))
            assert last_exc is not None
            raise last_exc

        return sync_wrapper

    if func is not None:
        return decorator(func)
    return decorator
