package dev.playforge.sandbox.docker;

import dev.playforge.common.CancellationToken;
import dev.playforge.process.ExecResult;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/** The Docker operations the sandbox needs. Working directory inside containers is /workspace. */
public interface DockerOps {

    /** True when the Docker daemon answers. */
    boolean available();

    /** The daemon's version; null when it does not answer ("" when it answers but the version is unknown). */
    default String serverVersion() {
        return available() ? "" : null;
    }

    /** True when the image exists locally ({@code docker image inspect}). */
    boolean imageExists(String image);

    /** Id of the image the tag points to now; null when unknown. */
    default String imageId(String image) {
        return null;
    }

    /** Id of the image a container was created from; null when unknown. */
    default String containerImageId(String containerId) {
        return null;
    }

    /** Starts a detached container and returns its id. */
    String runDetached(DockerRunSpec spec);

    /** {@code docker exec -i -w /workspace <id> cmd...}; stdin may be null. */
    ExecResult exec(String containerId, List<String> cmd, byte[] stdin, Duration timeout,
                    CancellationToken cancel, Consumer<String> stdoutLine);

    /** Makes /workspace mirror hostDir (excluding node_modules, dist, .git). */
    void copyIn(String containerId, Path hostDir);

    /** Makes hostDir mirror /workspace (excluding node_modules, dist, .git). */
    void copyOut(String containerId, Path hostDir);

    /**
     * Makes hostDir mirror /workspace/&lt;relativePath&gt;.
     * @throws IllegalArgumentException if relativePath is absolute or contains ".."
     * @throws IllegalStateException    if the directory does not exist in the container
     */
    void copyDirOut(String containerId, String relativePath, Path hostDir);

    /** {@code docker rm -f}; a missing container is not an error. */
    void remove(String containerId);

    /** {@code docker rm -f <name>}: removes the container with exactly this name; a missing one is not an error. */
    void removeNamed(String name);

    boolean healthy(String containerId);

    /** Force-removes every container carrying all of these labels; returns how many were removed. */
    int removeLabeled(java.util.Map<String, String> labels);

    /** Ids of running containers carrying all of these labels. */
    List<String> findRunning(java.util.Map<String, String> labels);

    /** Creates the network unless it exists; {@code internal} = no route out of the host. */
    void ensureNetwork(String name, boolean internal);

    /** Attaches a running container to another network. */
    void connect(String network, String containerId);

    /** The container's IP address on that network; empty when it is not attached. */
    String containerIp(String containerId, String network);
}
