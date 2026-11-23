package dev.playforge.api.dto;

import dev.playforge.run.Pipeline;

import java.time.Instant;
import java.util.List;

/**
 * @param previewAvailable a playtested build of this project can be played at /preview/{id}/
 * @param pipeline         the project's first run's pipeline, which its follow-ups inherit
 */
public record ProjectView(String id, String title, String prompt, Instant createdAt, boolean previewAvailable,
                          Pipeline pipeline, List<RunView> runs) {}
