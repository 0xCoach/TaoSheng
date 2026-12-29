import java.util.Locale;

/** 仅决定该测试哪张图，探测不通过时继续用 CPU。 */
public final class EnvCandidate {
    public static String select(String soc, String platform) {
        String id = soc.trim().toUpperCase(Locale.ROOT);
        switch (id) {
            case "SM8450":
            case "SM8475":
            case "SM8550":
            case "SM8650":
            case "SM8750":
            case "SM8850":
                return id;
            default:
                String detail = (soc + " " + platform).toLowerCase(Locale.ROOT);
                if (id.startsWith("SM") || detail.contains("qualcomm") || detail.contains("qcom"))
                    return "cpu";
                if (detail.contains("kirin") || detail.contains("hisilicon") ||
                    detail.contains("hisi_") || detail.contains("zhuoyitong") ||
                    detail.contains("卓易通") || detail.contains("droidlink"))
                    return "kirin-nnapi";
                return "cpu";
        }
    }

    public static void main(String[] args) {
        if (args.length != 2) throw new IllegalArgumentException("芯片型号和平台标识");
        System.out.println(select(args[0], args[1]));
    }
}
