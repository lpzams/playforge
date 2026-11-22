package dev.playforge.api;

import dev.playforge.setup.SetupChecker;
import dev.playforge.setup.SetupReport;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Whether the prerequisites of the current configuration are in place, and how to fix the missing ones. */
@RestController
public class SetupController {

    private final SetupChecker checker;

    public SetupController(SetupChecker checker) {
        this.checker = checker;
    }

    /** Cached for a short while; {@code ?fresh=1} (the setup page's "重新检查") checks again now. */
    @GetMapping("/api/setup")
    public SetupReport setup(@RequestParam(defaultValue = "0") String fresh) {
        return checker.report(fresh.equals("1") || fresh.equalsIgnoreCase("true"));
    }
}
