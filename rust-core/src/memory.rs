use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

type LibcInt = std::os::raw::c_int;

#[cfg(target_os = "android")]
extern "C" {
    fn malloc_trim(pad: usize) -> LibcInt;
}

/// Explicit native heap trim calling bionic libc `malloc_trim(0)` on Android.
/// Physically releases unmapped heap memory pages back to the Linux kernel/lmkd.
pub fn release_native_heap() {
    #[cfg(target_os = "android")]
    unsafe {
        let _ = malloc_trim(0);
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct NativeMemoryStats {
    pub cached_channels_count: usize,
    pub cached_categories_count: usize,
    pub live_sessions_count: usize,
    pub trim_events_count: usize,
    pub last_trim_level: i32,
    pub approximate_allocated_bytes: usize,
}

static TRIM_COUNT: AtomicUsize = AtomicUsize::new(0);
static LAST_LEVEL: AtomicUsize = AtomicUsize::new(0);

/// Android ComponentCallbacks2 trim memory levels:
pub const TRIM_MEMORY_RUNNING_MODERATE: i32 = 5;
pub const TRIM_MEMORY_RUNNING_LOW: i32 = 10;
pub const TRIM_MEMORY_RUNNING_CRITICAL: i32 = 15;
pub const TRIM_MEMORY_UI_HIDDEN: i32 = 20;
pub const TRIM_MEMORY_BACKGROUND: i32 = 40;
pub const TRIM_MEMORY_MODERATE: i32 = 60;
pub const TRIM_MEMORY_COMPLETE: i32 = 80;

/// Central memory manager coordinating all native allocations, scratchpads, and caches.
pub fn trim_native_memory(level: i32) -> NativeMemoryStats {
    TRIM_COUNT.fetch_add(1, Ordering::Relaxed);
    LAST_LEVEL.store(level as usize, Ordering::Relaxed);

    // 1. Trim Data Store in-memory caches if critical or backgrounded
    if level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL {
        crate::data_store::shrink_data_store_capacity();
    }

    // 2. Clear transient HTTP and search caches
    if level >= TRIM_MEMORY_UI_HIDDEN {
        crate::search::clear_search_scratch();
    }

    // 3. Compact native allocator heap via bionic libc malloc_trim
    release_native_heap();

    get_native_memory_stats()
}

pub fn get_native_memory_stats() -> NativeMemoryStats {
    let (channels, categories) = crate::data_store::get_store_counts();
    NativeMemoryStats {
        cached_channels_count: channels,
        cached_categories_count: categories,
        live_sessions_count: 0,
        trim_events_count: TRIM_COUNT.load(Ordering::Relaxed),
        last_trim_level: LAST_LEVEL.load(Ordering::Relaxed) as i32,
        approximate_allocated_bytes: channels * 256 + categories * 64,
    }
}
