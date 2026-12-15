package org.luminants.client.net;

/** Safe, non-secret exception presented to UI; raw server message/body is discarded. */
public final class BackendError extends RuntimeException {
    public enum Code {
        OFFLINE, TIMEOUT, SESSION_EXPIRED, AUTH_REJECTED, ELY_PROOF_FAILED,
        IDENTITY_MISMATCH, REQUEST_FAILED, RATE_LIMITED, INVALID_MESSAGE,
        PROTOCOL_ERROR, CONFLICT, NOT_FOUND, UNAVAILABLE, CLOSED
    }

    private final Code code;
    private final boolean retryable;

    public BackendError(Code code) { this(code, code == Code.OFFLINE || code == Code.TIMEOUT
            || code == Code.UNAVAILABLE || code == Code.RATE_LIMITED); }

    public BackendError(Code code, boolean retryable) {
        super(message(code), null, false, false);
        this.code = code;
        this.retryable = retryable;
    }

    public Code code() { return code; }
    public boolean retryable() { return retryable; }
    public ClientSnapshot.Failure asFailure() {
        return new ClientSnapshot.Failure(code.name(), getMessage(), retryable);
    }

    private static String message(Code code) {
        return switch (code) {
            case OFFLINE -> "Сервер недоступен. Проверьте подключение и повторите попытку.";
            case TIMEOUT -> "Сервер не ответил вовремя. Проверьте состояние перед повтором.";
            case SESSION_EXPIRED -> "Сессия или подтверждение Ely.by истекли. Войдите снова.";
            case AUTH_REJECTED -> "Не удалось подтвердить сессию. Повторите вход.";
            case ELY_PROOF_FAILED -> "Не удалось подтвердить Ely.by. Проверьте профиль и повторите вход.";
            case IDENTITY_MISMATCH -> "UUID подтверждённого Ely.by профиля не совпадает с выбранным профилем.";
            case REQUEST_FAILED -> "Операция отклонена сервером. Обновите состояние перед повтором.";
            case RATE_LIMITED -> "Слишком много запросов. Повторите позже.";
            case INVALID_MESSAGE, PROTOCOL_ERROR -> "Получен некорректный ответ сервера.";
            case CONFLICT -> "Действие невозможно в текущем состоянии матча.";
            case NOT_FOUND -> "Запрошенные данные отсутствуют.";
            case UNAVAILABLE -> "Сервис временно недоступен.";
            case CLOSED -> "Сетевой клиент закрыт.";
        };
    }

    static BackendError websocket(String code) {
        return switch (code) {
            case "SESSION_EXPIRED" -> new BackendError(Code.SESSION_EXPIRED);
            case "RATE_LIMITED" -> new BackendError(Code.RATE_LIMITED);
            case "INVALID_MESSAGE" -> new BackendError(Code.INVALID_MESSAGE);
            default -> new BackendError(Code.REQUEST_FAILED);
        };
    }

    static BackendError http(int code) {
        return switch (code) {
            case 400 -> new BackendError(Code.REQUEST_FAILED);
            case 401, 403 -> new BackendError(Code.SESSION_EXPIRED);
            case 404 -> new BackendError(Code.NOT_FOUND);
            case 409 -> new BackendError(Code.CONFLICT);
            case 429 -> new BackendError(Code.RATE_LIMITED);
            case 500, 502, 503, 504 -> new BackendError(Code.UNAVAILABLE);
            default -> new BackendError(Code.REQUEST_FAILED);
        };
    }
}
