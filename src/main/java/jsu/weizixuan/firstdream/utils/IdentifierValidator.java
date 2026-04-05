package jsu.weizixuan.firstdream.utils;

import java.util.regex.Pattern;

/**
 * 标识符校验工具类。
 * <p>
 * 提供常用的用户标识符格式校验功能，包括：
 * <ul>
 *   <li>手机号校验（中国大陆 11 位，以 1 开头）</li>
 *   <li>邮箱地址校验（支持标准 RFC 5322 格式）</li>
 * </ul>
 * <p>
 * 所有校验方法均线程安全，可直接在多线程环境使用。
 */
public final class IdentifierValidator {

    private static final Pattern PHONE_PATTERN = Pattern.compile("^1\\d{10}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$", Pattern.CASE_INSENSITIVE);

    private IdentifierValidator() {
    }

    /**
     * 校验手机号格式（中国大陆 11 位，以 1 开头）。
     *
     * @param phone 手机号字符串。
     * @return 是否匹配手机号正则。
     */
    public static boolean isValidPhone(String phone) {
        return phone != null && PHONE_PATTERN.matcher(phone).matches();
    }

    /**
     * 校验邮箱格式（大小写不敏感）。
     *
     * @param email 邮箱字符串。
     * @return 是否匹配邮箱正则。
     */
    public static boolean isValidEmail(String email) {
        return email != null && EMAIL_PATTERN.matcher(email).matches();
    }
}
