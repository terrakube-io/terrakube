package io.terrakube.api;

import io.terrakube.api.repository.HistoryRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.History;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HistoryRepositoryTest extends ServerApplicationTests {

    @Autowired
    HistoryRepository historyRepository;

    @Autowired
    WorkspaceRepository workspaceRepository;

    @Autowired
    OrganizationRepository organizationRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void findsJobHistoryAndBaselineBeforeTimestamp() throws Exception {
        Organization organization = organizationRepository
                .findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();

        Workspace workspace = new Workspace();
        workspace.setName("test-history-" + UUID.randomUUID());
        workspace.setSource("https://github.com/terrakube-io/terrakube-docker-compose.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.5.0");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);

        try {
            History h1 = new History();
            h1.setWorkspace(workspace);
            h1.setJobReference("101");
            h1.setSerial(1);
            h1.setMd5("md5-initial");
            h1.setLineage("lineage-test");
            h1.setOutput("https://output-1");
            h1 = historyRepository.saveAndFlush(h1);

            Thread.sleep(50);

            History h2 = new History();
            h2.setWorkspace(workspace);
            h2.setJobReference("102");
            h2.setSerial(2);
            h2.setMd5("md5-updated");
            h2.setLineage("lineage-test");
            h2.setOutput("https://output-2");
            h2 = historyRepository.saveAndFlush(h2);

            // 1. Find by workspace and jobReference
            Optional<History> foundJobHistory = historyRepository
                    .findFirstByWorkspaceAndJobReferenceOrderByCreatedDateDesc(workspace, "102");
            assertThat(foundJobHistory).isPresent();
            assertThat(foundJobHistory.get().getSerial()).isEqualTo(2);
            assertThat(foundJobHistory.get().getMd5()).isEqualTo("md5-updated");

            // 2. Find baseline before h2.createdDate (should find h1)
            Optional<History> foundBaseline = historyRepository
                    .findFirstByWorkspaceAndCreatedDateLessThanEqualAndIdNotOrderByCreatedDateDescIdDesc(
                            workspace, h2.getCreatedDate(), h2.getId());
            assertThat(foundBaseline).isPresent();
            assertThat(foundBaseline.get().getJobReference()).isEqualTo("101");
            assertThat(foundBaseline.get().getSerial()).isEqualTo(1);

            // 3. Find baseline before h1.createdDate (none before h1)
            Optional<History> noneBeforeH1 = historyRepository
                    .findFirstByWorkspaceAndCreatedDateLessThanEqualAndIdNotOrderByCreatedDateDescIdDesc(
                            workspace, h1.getCreatedDate(), h1.getId());
            assertThat(noneBeforeH1).isEmpty();
        } finally {
            historyRepository.deleteAll(historyRepository.findByWorkspace(workspace));
            workspaceRepository.delete(workspace);
        }
    }

    @Test
    void breaksCreatedDateTiesByIdDescending() {
        Organization organization = organizationRepository
                .findById(UUID.fromString("d9b58bd3-f3fc-4056-a026-1163297e80a8")).orElseThrow();

        Workspace workspace = new Workspace();
        workspace.setName("test-history-tie-" + UUID.randomUUID());
        workspace.setSource("https://github.com/terrakube-io/terrakube-docker-compose.git");
        workspace.setBranch("main");
        workspace.setTerraformVersion("1.5.0");
        workspace.setOrganization(organization);
        workspace = workspaceRepository.save(workspace);

        try {
            // Two tied pairs one minute apart. Pair one is inserted lower id first, pair two higher id
            // first, so an insertion or physical-order tie-break returns the wrong row in one of the lookups.
            String pairOneLow = "00000000-0000-0000-0000-000000000001";
            String pairOneHigh = "00000000-0000-0000-0000-000000000002";
            String pairTwoLow = "00000000-0000-0000-0000-000000000003";
            String pairTwoHigh = "00000000-0000-0000-0000-000000000004";
            String laterId = "00000000-0000-0000-0000-000000000005";
            Timestamp t1 = new Timestamp(1_700_000_000_000L);
            Timestamp t2 = new Timestamp(t1.getTime() + 60_000L);
            Timestamp t3 = new Timestamp(t1.getTime() + 120_000L);

            History oneLow = saveHistory(workspace, "301");
            History oneHigh = saveHistory(workspace, "302");
            History twoHigh = saveHistory(workspace, "303");
            History twoLow = saveHistory(workspace, "304");
            History later = saveHistory(workspace, "305");

            // Auditing sets created_date on insert, so pin the ids and dates explicitly.
            pinHistory(oneLow, pairOneLow, t1);
            pinHistory(oneHigh, pairOneHigh, t1);
            pinHistory(twoHigh, pairTwoHigh, t2);
            pinHistory(twoLow, pairTwoLow, t2);
            pinHistory(later, laterId, t3);

            Optional<History> atT1 = historyRepository
                    .findFirstByWorkspaceAndCreatedDateLessThanEqualAndIdNotOrderByCreatedDateDescIdDesc(
                            workspace, t1, UUID.fromString(laterId));
            assertThat(atT1).isPresent();
            assertThat(atT1.get().getId()).isEqualTo(UUID.fromString(pairOneHigh));

            Optional<History> atT2 = historyRepository
                    .findFirstByWorkspaceAndCreatedDateLessThanEqualAndIdNotOrderByCreatedDateDescIdDesc(
                            workspace, t2, UUID.fromString(laterId));
            assertThat(atT2).isPresent();
            assertThat(atT2.get().getId()).isEqualTo(UUID.fromString(pairTwoHigh));
        } finally {
            historyRepository.deleteAll(historyRepository.findByWorkspace(workspace));
            workspaceRepository.delete(workspace);
        }
    }

    private void pinHistory(History history, String id, Timestamp createdDate) {
        jdbcTemplate.update("UPDATE history SET id = ?, created_date = ? WHERE id = ?",
                id, createdDate, history.getId().toString());
    }

    private History saveHistory(Workspace workspace, String jobReference) {
        History history = new History();
        history.setWorkspace(workspace);
        history.setJobReference(jobReference);
        history.setSerial(1);
        history.setMd5("md5-" + jobReference);
        history.setLineage("lineage-test");
        history.setOutput("https://output-" + jobReference);
        return historyRepository.saveAndFlush(history);
    }
}
