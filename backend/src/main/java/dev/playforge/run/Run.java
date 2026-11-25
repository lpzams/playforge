package dev.playforge.run;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

@Data
@TableName("runs")
public class Run {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String projectId;
    private String instruction;
    private RunStatus status;
    private String error;
    private String baseCommit;
    private String resultCommit;
    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;
    /** {@link Markup} as JSON; null for a plain text request. */
    private String markup;
    /** GENERATE for rows written before P8-3 (column default). */
    private RunKind kind;
    /** RESTORE: the run whose version was put back. */
    private Long restoredFrom;
    /** FULL for rows written before P10 (column default). */
    private Pipeline pipeline;
    /** A run that kept this (failed or cancelled) run's uncommitted code and started at the review; otherwise null. */
    private Long continueOf;
}
