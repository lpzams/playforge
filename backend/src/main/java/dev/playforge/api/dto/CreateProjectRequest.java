package dev.playforge.api.dto;

import dev.playforge.run.Pipeline;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** @param pipeline optional; SINGLE makes this project a single-agent control group (default FULL) */
public record CreateProjectRequest(@NotBlank @Size(max = 4000) String prompt, Pipeline pipeline) {}
