package jsu.weizixuan.firstdream.module.auth.model;

public enum IdentifierType {
    /**
     * 手机号
     */
    PHONE,
    /**
     * 邮箱
     */
    EMAIL;

    public static IdentifierType fromString(String value) {
        if (value == null) {
            throw new IllegalArgumentException("identifier type required");
        }
        return switch (value.toLowerCase()) {
            case "phone", "mobile" -> PHONE;
            case "email" -> EMAIL;
            default -> throw new IllegalArgumentException("Unsupported identifier type: " + value);
        };
    }
}
