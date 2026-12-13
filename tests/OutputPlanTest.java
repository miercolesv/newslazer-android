package org.newslazer.mobile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class OutputPlanTest {
    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("publication-plan-");
        try {
            roundTrip(work);
            rejectInvalidPathsWithoutReplacingPlan(work);
            rejectCorruptPlan(work);
        } finally {
            try (Stream<Path> paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(path);
                }
            }
        }
        System.out.println("OutputPlan tests passed.");
    }

    private static void roundTrip(Path work) throws IOException {
        assert OutputPlan.load(work.toFile()) == null;
        Path incoming = Files.createDirectory(work.resolve("incoming"));
        Path extracted = Files.createDirectory(work.resolve("extracted"));
        Path first = Files.write(incoming.resolve("parts.7z"), new byte[]{1, 2, 3});
        Path second = Files.createFile(extracted.resolve("caf\u00e9.txt"));
        List<String> keys = Arrays.asList("incoming/parts.7z", "extracted/caf\u00e9.txt");
        OutputPlan committed = OutputPlan.commit(work.toFile(), keys, "Saved", Collections.singleton(2));
        assert committed.files.size() == 2;
        Files.delete(first);
        Files.delete(second);

        OutputPlan restored = OutputPlan.load(work.toFile());
        assert restored.summary.equals("Saved");
        assert restored.skipped.equals(Collections.singleton(2));
        assert restored.files.get(0).key.equals(keys.get(0));
        assert restored.files.get(0).size == 3;
        assert restored.files.get(1).key.equals(keys.get(1));
        assert restored.files.get(1).size == 0;
    }

    private static void rejectInvalidPathsWithoutReplacingPlan(Path work) throws IOException {
        for (String key : Arrays.asList("incoming/../outputs.plan", "extracted/.", "incoming/C:file",
                "incoming/..\\outputs.plan", "incoming/absent", "other/parts.7z")) {
            try {
                OutputPlan.commit(work.toFile(), Collections.singletonList(key), "", Collections.emptySet());
                throw new AssertionError("Accepted an invalid key " + key);
            } catch (IOException expected) {
                assert OutputPlan.load(work.toFile()).summary.equals("Saved");
            }
        }
    }

    private static void rejectCorruptPlan(Path work) throws IOException {
        Files.write(work.resolve("outputs.plan"), new byte[]{0}, StandardOpenOption.APPEND);
        try {
            OutputPlan.load(work.toFile());
            throw new AssertionError("Accepted an output plan with trailing data");
        } catch (IOException expected) {
            // Corrupt plans must never trigger deletion or reconstruction of staged data.
        }
    }
}
