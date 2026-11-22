package dev.playforge.export;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The game name matches what the web shows: title.split(/[：:]/)[0].replace(/^一个/, ''). */
class RunExportsTest {

    @Test
    void gameNameLikeTheWeb() {
        assertThat(RunExports.gameName("一个接金币小游戏：玩家左右移动篮子")).isEqualTo("接金币小游戏");
        assertThat(RunExports.gameName("贪吃蛇:经典玩法")).isEqualTo("贪吃蛇");
        assertThat(RunExports.gameName("打砖块")).isEqualTo("打砖块");
        assertThat(RunExports.gameName("做一个跑酷：一个")).isEqualTo("做一个跑酷");
        assertThat(RunExports.gameName("：开头")).isEmpty();
        assertThat(RunExports.gameName((String) null)).isEmpty();
    }
}
