// The order of the moves a window is asked for.
//
// `setOuterPosition` goes through the event-loop queue; on Windows a caller that
// follows live window rects moves the window at once instead (`SetWindowPos`,
// see `TaoWindow.setOuterPositionPx`). Without an order between the two, a move
// queued earlier lands after the immediate one and wins: a satellite was put
// back beside the place its parent had before it was itself moved.

use std::collections::HashMap;
use std::sync::Mutex;

/// The moves of one window, numbered from 1 in the order they were asked for.
#[derive(Default)]
struct OuterMoves {
    /// The last one queued.
    queued: u64,
    /// The last one that no longer counts: applied, or superseded by an immediate move.
    settled: u64,
}

static OUTER_MOVES: Mutex<Option<HashMap<u64, OuterMoves>>> = Mutex::new(None);

fn with_moves<R>(handle: u64, f: impl FnOnce(&mut OuterMoves) -> R) -> R {
    let mut guard = OUTER_MOVES.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    f(guard.get_or_insert_with(HashMap::new).entry(handle).or_default())
}

/// Numbers a move about to be queued for [handle].
pub(crate) fn queue(handle: u64) -> u64 {
    with_moves(handle, |moves| {
        moves.queued += 1;
        moves.queued
    })
}

/// Settles queued move [number]; `false` when a later immediate move superseded it.
pub(crate) fn take(handle: u64, number: u64) -> bool {
    with_moves(handle, |moves| {
        if number <= moves.settled {
            return false;
        }
        moves.settled = number;
        true
    })
}

/// Drops every move still queued for [handle]: the window is being moved at once.
pub(crate) fn supersede(handle: u64) {
    with_moves(handle, |moves| moves.settled = moves.queued);
}

/// Whether [handle] has been asked to move and has not been moved yet.
pub(crate) fn is_queued(handle: u64) -> bool {
    let guard = OUTER_MOVES.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    guard
        .as_ref()
        .and_then(|map| map.get(&handle))
        .is_some_and(|moves| moves.queued > moves.settled)
}

/// Forgets a destroyed window.
pub(crate) fn forget(handle: u64) {
    let mut guard = OUTER_MOVES.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(map) = guard.as_mut() {
        map.remove(&handle);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queued_moves_apply_in_order() {
        let (first, second) = (queue(1), queue(1));
        assert!(is_queued(1));
        assert!(take(1, first));
        assert!(is_queued(1));
        assert!(take(1, second));
        assert!(!is_queued(1));
    }

    #[test]
    fn an_immediate_move_supersedes_the_queued_ones_only() {
        let stale = queue(2);
        supersede(2);
        assert!(!is_queued(2));
        let later = queue(2);
        assert!(!take(2, stale));
        assert!(take(2, later));
    }

    #[test]
    fn a_destroyed_window_leaves_nothing() {
        queue(3);
        forget(3);
        assert!(!is_queued(3));
    }
}
