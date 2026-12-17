package dev.johaan.recordwatch.alerts;

import dev.johaan.recordwatch.api.ApiInputs;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/watches")
class WatchController {
    private final WatchService watches;

    WatchController(WatchService watches) {
        this.watches = watches;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedWatch create(@Valid @RequestBody WatchRequest request) {
        return new CreatedWatch(watches.create(request.cik(), request.form(), request.webhookUrl()));
    }

    @GetMapping("/{id}/alerts")
    List<AlertView> alerts(@PathVariable UUID id) {
        return watches.alerts(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable UUID id) {
        watches.delete(id);
    }

    record WatchRequest(
            @NotBlank @Pattern(regexp = ApiInputs.CIK_PATTERN) String cik,
            @Size(max = 32) @Pattern(regexp = ApiInputs.FORM_PATTERN) String form,
            @NotBlank String webhookUrl
    ) {
    }

    record CreatedWatch(UUID id) {
    }
}
