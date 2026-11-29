package ledger;

/**
 * 账务异常。code 用于区分币种、金额、汇率等失败原因，便于上游按错误码做运营告警。
 */
public class LedgerException extends RuntimeException {
    private final String code;

    public LedgerException(String code, String message) {
        super(message);
        this.code = code;
    }

    public LedgerException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
