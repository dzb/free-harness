package com.jujin.harness.market;

/**
 * 运行时标定旋钮的单一读取面（审计 2026-11-19 F2）。
 *
 * <p>{@code value.*}/{@code aigu.*}/{@code collect.*} 这组键是<b>有意 sysprop-only</b>
 * 的运行时标定面：{@code ParameterCalibrationService} 在标定运行期经
 * {@code System.setProperty} 全局改旋钮（分钟级窗口），回测/评分引擎每次评估即时读取。
 * 它们不走容器配置链（@Symbol）——标定实验值不能被容器快照缓存。
 *
 * <p>此前 22 处 {@code System.getProperty} 散落在策略/采集类里，读取语义各自手写
 * （默认值格式、大小写比较、解析），改语义时无法一处检索。本类集中 typed 访问器：
 * 谁读旋钮、默认值几何，grep 本类即得全貌。
 */
public final class CalibrationSettings {

    private CalibrationSettings() {}

    /** double 旋钮（解析失败的容错在调用方按需处理——这里只做读取与默认）。 */
    public static String str(String key, String def) {
        return System.getProperty(key, def);
    }

    /** double 旋钮。 */
    public static double num(String key, double def) {
        return Double.parseDouble(System.getProperty(key, String.valueOf(def)));
    }

    /** int 旋钮。 */
    public static int intNum(String key, int def) {
        return Integer.parseInt(System.getProperty(key, String.valueOf(def)));
    }

    /** boolean 旋钮。 */
    public static boolean bool(String key, boolean def) {
        return Boolean.parseBoolean(System.getProperty(key, String.valueOf(def)));
    }

    /**
     * 标定旋钮指纹：收集 System.getProperties 中以任一 prefix 开头的 key（排序），
     * 计算 SHA-256 短 hex（16 位）；无匹配 key 时也为稳定默认指纹。
     */
    public static String fingerprint(String... prefixes) {
        var keys = new java.util.TreeSet<String>();
        if (prefixes != null) {
            for (String k : System.getProperties().stringPropertyNames()) {
                for (String p : prefixes) {
                    if (p != null && !p.isEmpty() && k.startsWith(p)) {
                        keys.add(k);
                        break;
                    }
                }
            }
        }
        var sb = new StringBuilder();
        for (String k : keys) sb.append(k).append('=').append(System.getProperty(k, "")).append('\n');
        if (keys.isEmpty()) sb.append("default\n");
        try {
            var d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", d[i]));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /** 标定运行是否在进行（全局旋钮正在被实验值覆盖）。 */
    public static boolean anySet(String... keys) {
        for (String k : keys) {
            if (System.getProperty(k) != null) return true;
        }
        return false;
    }
}
