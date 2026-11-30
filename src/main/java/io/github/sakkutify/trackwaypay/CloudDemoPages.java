package io.github.sakkutify.trackwaypay;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
@Profile("cloud-demo")
class CloudDemoPages {
    @GetMapping({"/dashboard", "/dashboard/"})
    String dashboard() {
        return "forward:/index.html";
    }

    @GetMapping("/healthz")
    @ResponseBody
    String health() {
        return "ok";
    }
}
