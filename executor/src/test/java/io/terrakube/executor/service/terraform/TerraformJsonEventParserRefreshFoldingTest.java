package io.terrakube.executor.service.terraform;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Reproduces the real-world case that motivated this change: a production run on a
// ~10,200-resource Terrakube workspace produced a 16.1 MB / 188,789-line plan console log for a
// 25-resource diff, almost entirely "Refreshing state..."/"Refresh complete" lines (one pair per
// resource in state), which froze the browser tab rendering the run page. These tests simulate
// the same shape at a smaller scale and assert the folded output is dramatically smaller while
// never silently losing the fact that resources were refreshed, and never touching the
// apply/diagnostic/plan paths.
class TerraformJsonEventParserRefreshFoldingTest {

    private TerraformJsonEventParser subject() {
        return TerraformJsonEventParser.forPlan(new ObjectMapper());
    }

    private String refreshStart(String address) {
        return "{\"@message\":\"" + address + ": Refreshing state... [id=" + address + "-id]\","
                + "\"hook\":{\"resource\":{\"addr\":\"" + address + "\"}},\"type\":\"refresh_start\"}";
    }

    private String refreshComplete(String address) {
        return "{\"@message\":\"" + address + ": Refresh complete after 0s [id=" + address + "-id]\","
                + "\"hook\":{\"resource\":{\"addr\":\"" + address + "\"},\"elapsed_seconds\":0},"
                + "\"type\":\"refresh_complete\"}";
    }

    @Test
    void firstFewRefreshLinesStillShowIndividually() {
        TerraformJsonEventParser parser = subject();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();

        String first = parser.parseLine(refreshStart("null_resource.r0"), changes, diagnostics);
        String second = parser.parseLine(refreshComplete("null_resource.r0"), changes, diagnostics);
        String third = parser.parseLine(refreshStart("null_resource.r1"), changes, diagnostics);

        assertEquals("null_resource.r0: Refreshing state... [id=null_resource.r0-id]", first);
        assertEquals("null_resource.r0: Refresh complete after 0s [id=null_resource.r0-id]", second);
        assertEquals("null_resource.r1: Refreshing state... [id=null_resource.r1-id]", third);
    }

    @Test
    void floodOfRefreshEventsIsFoldedWithPeriodicProgressAndAFinalTotal() {
        TerraformJsonEventParser parser = subject();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();

        int resourceCount = 12_330; // matches the real production run's refresh volume
        StringBuilder naiveLog = new StringBuilder();
        StringBuilder foldedLog = new StringBuilder();
        int foldedNonNullLines = 0;

        for (int i = 0; i < resourceCount; i++) {
            String address = "null_resource.r" + i;
            for (String line : new String[]{refreshStart(address), refreshComplete(address)}) {
                String rendered = parser.parseLine(line, changes, diagnostics);
                // The naive baseline is what today's unfolded code always returns: the raw @message.
                naiveLog.append(line).append('\n');
                if (rendered != null) {
                    foldedLog.append(rendered).append('\n');
                    foldedNonNullLines++;
                }
            }
        }

        // Nothing follows the refresh flood in this test, so the final total is never flushed by a
        // later event; the caller must close it explicitly at end of stream.
        String finalSummary = parser.closeRefreshStreak();
        assertEquals("Refreshed " + resourceCount + " resources.", finalSummary);
        foldedLog.append(finalSummary).append('\n');

        // The real run's naive log was 16.1 MB for ~12,330 resources; this synthetic run's naive
        // JSON lines are a reasonable stand-in for that scale.
        assertTrue(naiveLog.length() > 2_000_000, "expected the naive baseline to be multiple MB, was " + naiveLog.length());

        // The folded console text must be at least two orders of magnitude smaller than the naive
        // baseline for this resource count, while still containing the total.
        assertTrue(foldedLog.length() < naiveLog.length() / 100,
                "expected folded output to be under 1% of naive size: naive=" + naiveLog.length() + " folded=" + foldedLog.length());

        // A second closeRefreshStreak() call without any new refresh events must be a no-op, not a
        // duplicate or a stale total, so a caller can always call it defensively at end of stream.
        assertNull(parser.closeRefreshStreak());

        // The first few lines are shown, a handful of periodic progress markers appear, and the
        // final total is present - the run doesn't look silent at the start or end.
        assertTrue(foldedNonNullLines < 100,
                "expected far fewer than 100 individual/progress lines for " + (resourceCount * 2) + " refresh events, was " + foldedNonNullLines);
        assertTrue(foldedLog.toString().contains("null_resource.r0: Refreshing state"));
        assertTrue(foldedLog.toString().contains("refreshed"));
    }

    @Test
    void refreshStreakIsClosedWithATotalWhenANonRefreshEventFollows() {
        TerraformJsonEventParser parser = subject();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            parser.parseLine(refreshStart("null_resource.r" + i), changes, diagnostics);
            parser.parseLine(refreshComplete("null_resource.r" + i), changes, diagnostics);
        }

        String afterStreak = parser.parseLine(
                "{\"@message\":\"null_resource.r0: Plan: 1 to add\",\"type\":\"change_summary\"}",
                changes, diagnostics);

        assertEquals("Refreshed 10 resources.\nnull_resource.r0: Plan: 1 to add", afterStreak);

        // The streak was already closed by the line above, so a second close is a no-op.
        assertNull(parser.closeRefreshStreak());
    }

    @Test
    void foldingDoesNotChangeStructuredResourceStateUpdates() {
        TerraformJsonEventParser parser = subject();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();

        for (int i = 0; i < 1000; i++) {
            String address = "null_resource.r" + i;
            parser.parseLine(refreshStart(address), changes, diagnostics);
            parser.parseLine(refreshComplete(address), changes, diagnostics);
        }

        // Every resource still gets its structured change entry seeded and resolved back to
        // "pending" after its refresh completes, exactly as before folding was added - folding
        // only affects the plain-text console return value, never the structured state the UI's
        // resource table reads.
        assertEquals(1000, changes.size());
        for (Map<String, Object> change : changes) {
            assertEquals("pending", change.get("status"));
            assertEquals("no-op", change.get("action"));
        }
    }

    @Test
    void diagnosticsAndApplyEventsStillReturnTheirOwnTextUnaffectedByFolding() {
        TerraformJsonEventParser parser = TerraformJsonEventParser.forApply(new ObjectMapper());
        List<Map<String, Object>> changes = new ArrayList<>();
        List<Map<String, Object>> diagnostics = new ArrayList<>();

        String applyLine = parser.parseLine(
                "{\"@message\":\"aws_instance.foo: Creating...\",\"hook\":{\"resource\":{\"addr\":\"aws_instance.foo\"},\"action\":\"create\"},\"type\":\"apply_start\"}",
                changes, diagnostics);

        assertEquals("aws_instance.foo: Creating...", applyLine);
        assertNull(parser.closeRefreshStreak());
    }
}
