package btools.router;

import java.util.ArrayList;
import java.util.List;

/**
 * 讀取 BRouter VoiceHint 的 package-private 欄位（MIT 授權）。
 * turnInstructionMode=3（OsmAnd style）cmd 對照：
 * 1 直行、2 左轉、3 微左、4 急左、5 右轉、6 微右、7 急右、
 * 8 靠左、9 靠右、10 左迴轉、11 右迴轉、13 圓環、14 逆向圓環、15 迴轉。
 */
public final class VoiceHintAccess {
    private VoiceHintAccess() {}

    /** 每筆：{indexInTrack, cmd, roundaboutExit, distanceToNext, angle} */
    public static List<int[]> hints(OsmTrack track) {
        List<int[]> out = new ArrayList<>();
        if (track == null || track.voiceHints == null
                || track.voiceHints.list == null) return out;
        for (VoiceHint h : track.voiceHints.list) {
            out.add(new int[]{h.indexInTrack, h.cmd, h.roundaboutExit,
                    (int) Math.round(h.distanceToNext), (int) Math.round(h.angle)});
        }
        return out;
    }
}
