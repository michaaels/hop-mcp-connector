package io.github.michaaels.hop.mcp;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.hop.execution.Execution;
import org.apache.hop.execution.ExecutionState;
import org.apache.hop.execution.ExecutionType;
import org.apache.hop.execution.IExecutionInfoLocation;

/**
 * The runs that start in one execution location, newest first: those without a parent, and those
 * whose launcher the location never recorded. A remote run configuration records the run on the
 * server but not its launcher on the client, so Hop's own list without children leaves it out.
 */
final class HopTopLevelRuns {
  private static final int MAX_RECENT_STATES = 32;
  private static final int MAX_LOG_OF_A_RECENT_STATE = 64 * 1024;

  private final IExecutionInfoLocation location;
  private final Set<String> ids = new LinkedHashSet<>();
  private final Set<String> knownChildren = new HashSet<>();
  private final Set<String> knownParents = new HashSet<>();
  private final Map<String, Boolean> parentsBeyondTheListing = new HashMap<>();
  // A run follows what it started in the listing, and its state was read for that.
  private final Map<String, ExecutionState> recentStates =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ExecutionState> eldest) {
          return size() > MAX_RECENT_STATES;
        }
      };
  private final boolean listingCut;
  private Set<String> parentless;
  private int childReads;
  private boolean searchCut;

  HopTopLevelRuns(IExecutionInfoLocation location) throws Exception {
    this.location = location;
    List<String> newest =
        location.getExecutionIds(true, HopExecutionRepository.MAX_HISTORY_IDS + 1);
    listingCut = newest.size() > HopExecutionRepository.MAX_HISTORY_IDS;
    ids.addAll(
        listingCut
            ? newest.subList(0, HopExecutionRepository.MAX_HISTORY_IDS)
            : List.copyOf(newest));
    if (listingCut) ids.addAll(parentless());
  }

  /** Candidates, newest first. {@link #read} tells which of them are top-level runs. */
  Set<String> ids() {
    return ids;
  }

  /** Whether an older run with an unrecorded launcher may be missing from this list. */
  boolean mayMissOlderRuns() {
    return listingCut || searchCut;
  }

  /** The execution when it is a top-level run, otherwise null. */
  Execution read(String id) throws Exception {
    if (knownChildren.contains(id)) return null;
    if (childReads >= HopExecutionRepository.MAX_HISTORY_SCAN && !parentless().contains(id)) {
      searchCut = true;
      return null;
    }
    Execution execution = location.getExecution(id);
    if (execution == null) return null;
    if (execution.getParentId() == null || execution.getParentId().isBlank()) return execution;

    HopExecutionRelationships.Relationship relation = HopExecutionRelationships.read(execution);
    for (String parent : List.of(relation.parentId(), relation.launcherId())) {
      if (!isRecorded(parent)) continue;
      childReads++;
      // Its siblings are in the parent's state: one read instead of one for each of them.
      if (knownParents.add(parent)) {
        ExecutionState state = location.getExecutionState(parent, false);
        learnChildren(state);
        // A server sends the log along, which can be too long to keep.
        if (state != null
            && (state.getLoggingText() == null
                || state.getLoggingText().length() <= MAX_LOG_OF_A_RECENT_STATE)) {
          recentStates.put(parent, state);
        }
      }
      return null;
    }
    ExecutionType type = execution.getExecutionType();
    if (type == ExecutionType.Pipeline || type == ExecutionType.Workflow) return execution;
    childReads++;
    return null;
  }

  /** The state of a run, which may have been read for the ones that it started. */
  ExecutionState state(String id) throws Exception {
    ExecutionState recent = recentStates.remove(id);
    if (recent != null) return recent;
    ExecutionState state = location.getExecutionState(id, false);
    learnChildren(state);
    return state;
  }

  private void learnChildren(ExecutionState state) {
    if (state != null && state.getChildIds() != null) knownChildren.addAll(state.getChildIds());
  }

  private boolean isRecorded(String id) throws Exception {
    if (id.isEmpty()) return false;
    if (ids.contains(id)) return true;
    if (!listingCut) return false;
    // A parent starts before its children, so a cut listing can hold the child and not the parent.
    Boolean recorded = parentsBeyondTheListing.get(id);
    if (recorded == null) {
      recorded = location.getExecution(id) != null;
      parentsBeyondTheListing.put(id, recorded);
    }
    return recorded;
  }

  private Set<String> parentless() throws Exception {
    if (parentless == null) {
      parentless =
          new LinkedHashSet<>(
              location.getExecutionIds(false, HopExecutionRepository.MAX_HISTORY_SCAN + 1));
    }
    return parentless;
  }
}
