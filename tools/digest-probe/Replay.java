// 离线对照入口。通过 stdin/stdout 与本地测量脚本交换数据，不写文件或访问网络。
import app.resound.digest.core.DigestPrompt;
import app.resound.digest.core.TranscriptLineData;
import app.resound.net.Obj;
import kotlinx.datetime.LocalDate;
import kotlinx.datetime.TimeZone;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

class Replay {
    static String optional(Obj row, String key) {
        return row.isNull(key) ? null : row.getString(key);
    }
    public static void main(String[] args) throws Exception {
        var core = DigestPrompt.INSTANCE;
        var zone = TimeZone.Companion.of("Asia/Shanghai");
        var template = Files.readString(Path.of(args[0]));
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = input.readLine()) != null;) {
            var job = new Obj(line);
            var src = job.getJSONArray("lines");
            var rows = new ArrayList<TranscriptLineData>();
            for (int i = 0; i < src.length(); i++) {
                var r = src.getJSONObject(i);
                rows.add(new TranscriptLineData(r.getLong("id"), r.getLong("segmentId"), r.getLong("startAt"),
                    r.getLong("endAt"), r.getString("text"), optional(r,"speakerTag"), optional(r,"speakerName"),
                    null, null, null, null, false, optional(r,"voiceInputJson"), null, null));
            }
            var result = core.parse(job.getString("reply"), rows, zone, Set.of());
            var hints = core.doneHints(job.getString("reply"), rows, Set.of());
            var hash = MessageDigest.getInstance("SHA-256").digest((result.toString()+hints).getBytes(StandardCharsets.UTF_8));
            var transcript = core.transcript(rows,zone,Set.of(),Map.of()).getFirst();
            var day = java.time.LocalDate.parse(job.getString("day"));
            var date = new LocalDate(day.getYear(),day.getMonthValue(),day.getDayOfMonth());
            var system = core.system(template,date,"涛声");
            String calendar = null;
            try {
                String stable = (String) core.getClass().getMethod("stableSystem", String.class, String.class)
                    .invoke(core, template, "涛声");
                if (stable != null) {
                    system = stable;
                    calendar = (String) core.getClass().getMethod("batchCalendar", LocalDate.class).invoke(core, date);
                }
            } catch (NoSuchMethodException baseline) {
                // 基线还没有独立的日历消息。
            }
            System.out.println(new Obj().put("hash",HexFormat.of().formatHex(hash))
                .put("events",result.getFirst().size()).put("items",result.getSecond().size())
                .put("todos",result.getSecond().stream().filter(i -> i.getCategory().equals("待办")).count())
                .put("system",system).put("calendar",calendar)
                .put("transcript",transcript));
        }
    }
}
