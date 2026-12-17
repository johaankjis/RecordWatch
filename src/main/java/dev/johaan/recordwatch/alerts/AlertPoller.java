package dev.johaan.recordwatch.alerts;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;

import dev.johaan.recordwatch.edgar.EdgarCompanyNotFoundException;
import dev.johaan.recordwatch.edgar.EdgarGateway;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AlertPoller {
    private static final Logger log = LoggerFactory.getLogger(AlertPoller.class);

    private final EdgarGateway edgar;
    private final AlertStore store;

    AlertPoller(EdgarGateway edgar, AlertStore store) {
        this.edgar = edgar;
        this.store = store;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void poll() {
        var watchesByCik = store.pollTargets().stream().collect(groupingBy(
                AlertStore.PollTarget::cik, mapping(AlertStore.PollTarget::id, toList())));
        watchesByCik.forEach((cik, watches) -> {
            try {
                store.recordSnapshot(cik, watches, edgar.fetchRecentFilings(cik));
            } catch (EdgarCompanyNotFoundException | EdgarUnavailableException ex) {
                log.warn("Could not poll EDGAR for CIK {} ({})", cik, ex.getClass().getSimpleName());
            }
        });
    }
}
