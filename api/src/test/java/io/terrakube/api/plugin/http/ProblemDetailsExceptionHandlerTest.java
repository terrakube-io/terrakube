package io.terrakube.api.plugin.http;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProblemDetailsExceptionHandlerTest {

    @RestController
    static class AnyController {
        @GetMapping("/any")
        String any(@RequestParam int page) {
            if (page < 0) {
                throw new IllegalStateException("not Spring MVC's own");
            }
            return "ok";
        }
    }

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new AnyController())
            .setControllerAdvice(new ProblemDetailsExceptionHandler())
            .build();

    @Test
    void aRequestSpringMvcRefusesIsAnsweredAsAProblemDetail() throws Exception {
        mockMvc.perform(get("/any"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/any").param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void anyOtherExceptionIsNotItsToAnswer() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mockMvc.perform(get("/any").param("page", "-1")))
                .hasCauseInstanceOf(IllegalStateException.class);
    }
}
