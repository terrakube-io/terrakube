package io.terrakube.api.repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.terrakube.api.repository.JobRepository.QueueHead;

/** Builds the per-target queue heads from the rows of the JobRepository head queries. */
final class QueueHeads {

    private QueueHeads() {
    }

    /**
     * @param placeHolderRows   (target, oldest job id holding a place in that target's queue)
     * @param withoutPlaceRows  (target, job id) of dispatchable jobs that hold no place
     */
    static List<QueueHead> merge(List<Object[]> placeHolderRows, List<Object[]> withoutPlaceRows) {
        Map<String, Integer> oldestPlaceHolder = new HashMap<>();
        List<QueueHead> heads = new ArrayList<>();
        for (Object[] row : placeHolderRows) {
            String target = (String) row[0];
            int jobId = ((Number) row[1]).intValue();
            oldestPlaceHolder.put(target, jobId);
            heads.add(new QueueHead(jobId, target));
        }
        // No place-holding job ahead of it in its queue, so the admission check lets it through.
        for (Object[] row : withoutPlaceRows) {
            String target = (String) row[0];
            int jobId = ((Number) row[1]).intValue();
            if (jobId < oldestPlaceHolder.getOrDefault(target, Integer.MAX_VALUE)) {
                heads.add(new QueueHead(jobId, target));
            }
        }
        heads.sort(Comparator.comparingInt(QueueHead::jobId));
        return heads;
    }

    static List<Integer> jobIds(List<QueueHead> heads) {
        return heads.stream().map(QueueHead::jobId).toList();
    }
}
