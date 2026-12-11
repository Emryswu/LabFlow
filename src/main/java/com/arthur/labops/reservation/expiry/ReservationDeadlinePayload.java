package com.arthur.labops.reservation.expiry;

import java.time.Instant;

/**
 * 延迟消息的传输格式。
 *
 * <p>格式：
 * <ul>
 *   <li>带目标截止时间的审批：{@code 123@1732600000000}</li>
 *   <li>带目标截止时间的付款：{@code PAYMENT:123@1732600000000}</li>
 *   <li>旧版不带类型或不带时间的消息（{@code 123}、{@code PAYMENT:123}）解码后
 *       {@code deadlineEpochMs == null}，立即触发。</li>
 * </ul>
 */
public final class ReservationDeadlinePayload {

    private ReservationDeadlinePayload() {
    }

    public static String encode(ReservationDeadlineKind kind, Long reservationId) {
        return kind == ReservationDeadlineKind.APPROVAL
                ? reservationId.toString()
                : kind.name() + ":" + reservationId;
    }

    public static String encode(ReservationDeadlineKind kind, Long reservationId, Instant deadline) {
        String base = encode(kind, reservationId);
        return deadline == null ? base : base + "@" + deadline.toEpochMilli();
    }

    /** @return 解码出的截止信息；消息体无法使用时返回 null */
    public static Decoded decode(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        String trimmed = payload.trim();
        int separator = trimmed.indexOf(':');
        ReservationDeadlineKind kind = ReservationDeadlineKind.APPROVAL;
        String rest = trimmed;
        if (separator >= 0) {
            try {
                kind = ReservationDeadlineKind.valueOf(trimmed.substring(0, separator));
            } catch (IllegalArgumentException ignored) {
                return null;
            }
            rest = trimmed.substring(separator + 1);
        }

        int atIndex = rest.indexOf('@');
        String idPart = rest;
        Long deadlineEpochMs = null;
        if (atIndex >= 0) {
            idPart = rest.substring(0, atIndex);
            String timestampPart = rest.substring(atIndex + 1);
            if (timestampPart.isEmpty()) {
                return null;
            }
            try {
                deadlineEpochMs = Long.valueOf(timestampPart);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        try {
            return new Decoded(kind, Long.valueOf(idPart), deadlineEpochMs);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public record Decoded(ReservationDeadlineKind kind, Long reservationId, Long deadlineEpochMs) {

        public Decoded(ReservationDeadlineKind kind, Long reservationId) {
            this(kind, reservationId, null);
        }

        public Instant deadlineInstant() {
            return deadlineEpochMs == null ? null : Instant.ofEpochMilli(deadlineEpochMs);
        }
    }
}
