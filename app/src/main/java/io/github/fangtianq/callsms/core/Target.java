package io.github.fangtianq.callsms.core;

/**
 * 两类目标数据：通话记录 / 短信记录。
 *
 * 列名以 AOSP 为准，小米/HyperOS 在这两张表上基本保持 AOSP 结构（会多几列，但我们不去碰）。
 */
public enum Target {

    CALL(
            "通话记录",
            "com.android.providers.contacts",
            "android.process.acore",
            "com.android.providers.contacts",
            "com.android.providers.contacts.CallLogProvider",
            "content://call_log/calls",
            "number",
            "date",
            "type",
            null
    ),

    SMS(
            "短信记录",
            "com.android.providers.telephony",
            "com.android.phone",
            "com.android.phone",
            "com.android.providers.telephony.SmsProvider",
            "content://sms",
            "address",
            "date",
            "type",
            "body"
    );

    public final String label;
    /** provider 所在包名，也是模块 scope */
    public final String providerPackage;
    /**
     * provider 实际运行的进程名 —— 注意它和包名并不同名：
     * AOSP 里 TelephonyProvider 在 com.android.phone（sharedUserId android.uid.phone），
     * ContactsProvider 在 android.process.acore。模块判断 scope 时绝不能用进程名比对（issue #2）。
     */
    public final String providerProcess;
    /**
     * 桥接接收器的注册包 / 广播投递包 —— 必须是「进程本尊包」，不能用 createPackageContext 合成。
     *
     * AMS 给动态接收器做 setPackage 过滤时，比的是接收器所在进程的本尊包名，而不是注册时
     * context.getPackageName() 伪造出来的包名。短信 provider 跑在 com.android.phone 进程，
     * 本尊包就是 com.android.phone —— 若用 createPackageContext("com.android.providers.telephony")
     * 注册，filter 记的还是 com.android.phone，App 用 setPackage(telephony) 发就投递不到（issue #1 二次）。
     * 这两个包与各自 provider 同 uid，注册接收器后 getContentResolver() 仍是本进程 uid，直接放行。
     */
    public final String bridgePackage;
    /** provider 实现类（仅用于日志/诊断） */
    public final String providerClass;
    public final String uri;
    /** 号码列 */
    public final String numberColumn;
    public final String dateColumn;
    public final String typeColumn;
    /** 正文列，通话记录没有 */
    public final String textColumn;

    Target(String label, String providerPackage, String providerProcess, String bridgePackage,
           String providerClass, String uri,
           String numberColumn, String dateColumn, String typeColumn, String textColumn) {
        this.label = label;
        this.providerPackage = providerPackage;
        this.providerProcess = providerProcess;
        this.bridgePackage = bridgePackage;
        this.providerClass = providerClass;
        this.uri = uri;
        this.numberColumn = numberColumn;
        this.dateColumn = dateColumn;
        this.typeColumn = typeColumn;
        this.textColumn = textColumn;
    }

    public boolean hasText() {
        return textColumn != null;
    }

    /** 可选类型：value 落库，label 给人看 */
    public static final class Kind {
        public final int value;
        public final String label;

        Kind(int value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    public Kind[] kinds() {
        if (this == CALL) {
            return new Kind[]{
                    new Kind(1, "来电"),
                    new Kind(2, "去电"),
                    new Kind(3, "未接"),
                    new Kind(5, "拒接"),
                    new Kind(6, "已拦截"),
                    new Kind(4, "语音信箱"),
            };
        }
        return new Kind[]{
                new Kind(1, "收件（来信）"),
                new Kind(2, "发件（去信）"),
                new Kind(3, "草稿"),
                new Kind(4, "发件箱"),
                new Kind(5, "发送失败"),
                new Kind(6, "待发送"),
        };
    }

    public String kindLabel(int value) {
        for (Kind k : kinds()) {
            if (k.value == value) {
                return k.label;
            }
        }
        return "类型" + value;
    }

    public static Target of(String name) {
        for (Target t : values()) {
            if (t.name().equals(name)) {
                return t;
            }
        }
        return CALL;
    }

    /** 该包是否为本模块的 scope */
    public static boolean isScopePackage(String pkg) {
        for (Target t : values()) {
            if (t.providerPackage.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /** 该包是否可作为桥接注册包（进程本尊包，如 com.android.phone） */
    public static boolean isBridgePackage(String pkg) {
        for (Target t : values()) {
            if (t.bridgePackage.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /** 该包是 scope 包或桥接包都算「合法 Context」 */
    public static boolean isKnownPackage(String pkg) {
        return isScopePackage(pkg) || isBridgePackage(pkg);
    }

    /** 按进程名找唯一承载的 provider */
    public static Target ofProcess(String processName) {
        for (Target t : values()) {
            if (t.providerProcess.equals(processName)) {
                return t;
            }
        }
        return null;
    }
}
