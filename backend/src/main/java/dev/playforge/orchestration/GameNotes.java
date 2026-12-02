package dev.playforge.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.playforge.run.Run;
import dev.playforge.run.RunKind;
import dev.playforge.run.RunStatus;
import dev.playforge.run.Step;
import dev.playforge.run.StepStatus;
import dev.playforge.run.StepType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * GAME.md: the game's requirement record, kept in the project's repository next to the code. A new version's coder
 * starts in a fresh sandbox with nothing but its own request and the code, so it can't know what earlier versions
 * promised the player and may drop it; the playthrough only checks the new request, so nothing notices. The record
 * lists every version's request and what its playthrough verified, plus the open review findings of the latest one.
 *
 * <p>The platform writes it from the database at every commit; the agents only read it (an edit made in the sandbox
 * is reverted), so an agent can't make a hard requirement disappear by deleting its line.
 */
public final class GameNotes {

    public static final String FILE = "GAME.md";

    static final int MAX_VERIFIED = 8;
    static final int MAX_OPEN = 10;
    static final int MAX_REQUEST = 2000;

    private GameNotes() {
    }

    /**
     * One entry of the record. {@code restoredTo} is set for a "回到第 N 版" entry (whose request is then null): the
     * versions after N were undone.
     */
    public record Version(int number, String request, List<String> verified, Integer restoredTo) {
        public Version {
            verified = verified == null ? List.of() : List.copyOf(verified);
        }
    }

    public static String render(List<Version> versions, List<String> open) {
        StringBuilder md = new StringBuilder();
        md.append("# 需求记录\n\n")
                .append("> 这份文件由 PlayForge 平台根据每一版的生成记录自动写入，不要修改它（改了也会被平台还原）。\n")
                .append("> 写代码前先读：下面每一版答应过玩家的功能，除非新需求明确要改，否则都要保留。\n");
        for (Version v : versions) {
            md.append('\n');
            if (v.restoredTo() != null) {
                md.append("## 第 ").append(v.number()).append(" 版：回到第 ").append(v.restoredTo()).append(" 版\n\n")
                        .append("第 ").append(v.restoredTo()).append(" 版之后各版的改动都已撤销，上面只保留到第 ")
                        .append(v.restoredTo()).append(" 版为止的需求。\n");
                continue;
            }
            md.append("## 第 ").append(v.number()).append(" 版\n\n").append("需求：\n\n").append(quote(v.request())).append('\n');
            if (!v.verified().isEmpty()) {
                md.append("\n试玩验证过：\n\n");
                for (String s : v.verified()) md.append("- ").append(oneLine(s)).append('\n');
            }
        }
        if (open != null && !open.isEmpty()) {
            md.append("\n## 最新一版遗留的问题\n\n").append("审查提出、还没处理的意见，下一版可以顺手修：\n\n");
            for (String s : open) md.append("- ").append(oneLine(s)).append('\n');
        }
        return md.toString();
    }

    /**
     * The record as of {@code current} committing: the project's succeeded runs in order, then {@code current}
     * (still running). A restore run rolls the list back to what it was right after the version it restored.
     *
     * @param runs  every run of the project, oldest first (failed ones too: they keep the version numbers right)
     * @param steps a run's steps, oldest first
     */
    public static String build(List<Run> runs, Run current, Function<Long, List<Step>> steps, ObjectMapper json) {
        List<Version> list = new ArrayList<>();
        Map<Long, List<Version>> after = new HashMap<>();
        Map<Long, Integer> numbers = new HashMap<>();
        for (int i = 0; i < runs.size(); i++) numbers.put(runs.get(i).getId(), i + 1);

        for (Run r : runs) {
            boolean isCurrent = r.getId().equals(current.getId());
            if (!isCurrent && r.getStatus() != RunStatus.SUCCEEDED) continue;
            int number = numbers.get(r.getId());
            if (r.getKind() == RunKind.RESTORE && r.getRestoredFrom() != null) {
                List<Version> snapshot = after.get(r.getRestoredFrom());
                if (snapshot != null) list = new ArrayList<>(snapshot);
                Integer to = numbers.get(r.getRestoredFrom());
                if (to != null) list.add(new Version(number, null, List.of(), to));
            } else {
                list.add(new Version(number, r.getInstruction(), verified(steps.apply(r.getId()), json), null));
            }
            after.put(r.getId(), List.copyOf(list));
            if (isCurrent) break;
        }
        return render(list, open(steps.apply(current.getId()), json));
    }

    /** The passed assertions of the run's last playthrough. */
    static List<String> verified(List<Step> steps, ObjectMapper json) {
        JsonNode out = lastOutput(steps, StepType.PLAYTEST, json);
        if (out == null) return List.of();
        List<String> passed = new ArrayList<>();
        for (JsonNode a : out.path("details").path("aiPlay").path("assertions")) {
            if (a.path("passed").asBoolean(false) && a.path("message").isTextual() && !a.path("message").asText().isBlank()) {
                passed.add(a.path("message").asText());
                if (passed.size() == MAX_VERIFIED) break;
            }
        }
        return passed;
    }

    /**
     * Everything the run's last review reported: whatever came after it (a playthrough, the commit) fixed none of
     * it, so blockers left when the review rounds ran out and all the suggestions are still open.
     */
    static List<String> open(List<Step> steps, ObjectMapper json) {
        JsonNode out = lastOutput(steps, StepType.REVIEW, json);
        if (out == null) return List.of();
        List<String> open = new ArrayList<>();
        for (JsonNode i : out.path("issues")) {
            String message = i.path("message").asText("").strip();
            if (message.isEmpty()) continue;
            String where = i.path("file").asText("").strip();
            if (!where.isEmpty() && i.path("line").canConvertToInt() && i.path("line").asInt() > 0) where += ":" + i.path("line").asInt();
            String tag = "BLOCKER".equals(i.path("severity").asText()) ? "[必须修改，未修完]" : "[建议]";
            open.add(tag + " " + (where.isEmpty() ? "" : where + " ") + message);
            if (open.size() == MAX_OPEN) break;
        }
        return open;
    }

    private static JsonNode lastOutput(List<Step> steps, StepType type, ObjectMapper json) {
        for (int i = steps.size() - 1; i >= 0; i--) {
            Step s = steps.get(i);
            if (s.getType() != type || s.getStatus() != StepStatus.DONE || s.getOutputJson() == null) continue;
            try {
                return json.readTree(s.getOutputJson());
            } catch (JsonProcessingException e) {
                return null;
            }
        }
        return null;
    }

    private static String quote(String request) {
        String text = request == null ? "" : request.strip();
        if (text.length() > MAX_REQUEST) text = text.substring(0, MAX_REQUEST) + "…";
        StringBuilder q = new StringBuilder();
        for (String line : text.split("\\R", -1)) q.append("> ").append(line).append('\n');
        return q.toString();
    }

    private static String oneLine(String s) {
        return s.strip().replaceAll("\\s*\\R\\s*", " ");
    }
}
