package dev.playforge.api;

import dev.playforge.setup.SetupChecker;
import dev.playforge.setup.SetupReport;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Whether the prerequisites of the current configuration are in place, and how to fix the missing ones. */
@RestController
public class SetupController {

    private final SetupChecker checker;

    public SetupController(SetupChecker checker) {
        this.checker = checker;
    }

    @GetMapping("/api/setup")
    public SetupReport setup() {
        return checker.check();
    }
}
