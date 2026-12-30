package demo.v21;

import java.util.ArrayList;
import java.util.List;
import java.util.SequencedCollection;
import java.util.concurrent.Executors;

public class VirtualThreadAndSeq {

    public String firstAndLast(List<String> items) {
        SequencedCollection<String> seq = new ArrayList<>(items);
        if (seq.isEmpty()) {
            return "empty";
        }
        return seq.getFirst() + "->" + seq.reversed().getFirst();
    }

    public int runVirtualTask(String label, int seed) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var future = executor.submit(() -> label.length() + seed);
            return future.get();
        }
    }
}
