use std::collections::{HashMap, HashSet};

#[derive(Debug, Clone, Default)]
pub struct FilterStore {
    pub disabled_genres: HashMap<i32, HashSet<String>>,
    pub disabled_channels: HashMap<i32, HashSet<String>>,
    pub enabled_channels: HashMap<i32, HashSet<String>>,
    pub rename_prefixes: HashMap<i32, String>,
    pub rename_suffixes: HashMap<i32, String>,
    pub genre_renames: HashMap<i32, HashMap<String, String>>,
}

impl FilterStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn set_genre_disabled(&mut self, profile_id: i32, genre_id: String, disabled: bool) {
        let set = self.disabled_genres.entry(profile_id).or_default();
        if disabled {
            set.insert(genre_id);
        } else {
            set.remove(&genre_id);
        }
    }

    pub fn set_channel_disabled(&mut self, profile_id: i32, cmd: String, disabled: bool) {
        if disabled {
            self.disabled_channels.entry(profile_id).or_default().insert(cmd.clone());
            if let Some(en) = self.enabled_channels.get_mut(&profile_id) {
                en.remove(&cmd);
            }
        } else {
            self.enabled_channels.entry(profile_id).or_default().insert(cmd.clone());
            if let Some(dis) = self.disabled_channels.get_mut(&profile_id) {
                dis.remove(&cmd);
            }
        }
    }

    pub fn is_genre_disabled(&self, profile_id: i32, genre_id: &str) -> bool {
        self.disabled_genres
            .get(&profile_id)
            .map_or(false, |s| s.contains(genre_id))
    }

    pub fn is_channel_allowed(&self, profile_id: i32, cmd: &str, genre_id: &str) -> bool {
        if self.disabled_channels.get(&profile_id).map_or(false, |s| s.contains(cmd)) {
            return false;
        }
        if self.is_genre_disabled(profile_id, genre_id) {
            return self.enabled_channels.get(&profile_id).map_or(false, |s| s.contains(cmd));
        }
        true
    }

    pub fn set_rename(&mut self, profile_id: i32, prefix: String, suffix: String) {
        self.rename_prefixes.insert(profile_id, prefix);
        self.rename_suffixes.insert(profile_id, suffix);
    }

    pub fn apply_rename(&self, profile_id: i32, title: &str) -> String {
        let prefix = self.rename_prefixes.get(&profile_id).map(|s| s.as_str()).unwrap_or("");
        let suffix = self.rename_suffixes.get(&profile_id).map(|s| s.as_str()).unwrap_or("");
        if prefix.is_empty() && suffix.is_empty() {
            title.to_string()
        } else {
            format!("{prefix}{title}{suffix}")
        }
    }

    pub fn set_genre_rename(&mut self, profile_id: i32, genre_id: String, name: String) {
        self.genre_renames.entry(profile_id).or_default().insert(genre_id, name);
    }

    pub fn apply_genre_rename(&self, profile_id: i32, genre_id: &str, default_name: &str) -> String {
        self.genre_renames
            .get(&profile_id)
            .and_then(|m| m.get(genre_id))
            .cloned()
            .unwrap_or_else(|| default_name.to_string())
    }

    pub fn reset_profile(&mut self, profile_id: i32) {
        self.disabled_genres.remove(&profile_id);
        self.disabled_channels.remove(&profile_id);
        self.enabled_channels.remove(&profile_id);
        self.rename_prefixes.remove(&profile_id);
        self.rename_suffixes.remove(&profile_id);
        self.genre_renames.remove(&profile_id);
    }

    pub fn prune_stale_genres(&mut self, profile_id: i32, valid_ids: &HashSet<String>) -> bool {
        let mut changed = false;
        if let Some(dg) = self.disabled_genres.get_mut(&profile_id) {
            let before = dg.len();
            dg.retain(|id| valid_ids.contains(id));
            if dg.len() != before {
                changed = true;
            }
        }
        changed
    }

    pub fn load_snapshot(&mut self, snapshot: HashMap<i32, crate::api::SyncFilterState>) {
        self.disabled_genres.clear();
        self.disabled_channels.clear();
        self.enabled_channels.clear();
        self.rename_prefixes.clear();
        self.rename_suffixes.clear();
        self.genre_renames.clear();

        for (pid, st) in snapshot {
            let dg: HashSet<String> = st.disabled_genres.into_iter().filter(|(_, v)| *v).map(|(k, _)| k).collect();
            let dc: HashSet<String> = st.disabled_channels.into_iter().filter(|(_, v)| *v).map(|(k, _)| k).collect();
            let ec: HashSet<String> = st.enabled_channels.into_iter().filter(|(_, v)| *v).map(|(k, _)| k).collect();
            if !dg.is_empty() {
                self.disabled_genres.insert(pid, dg);
            }
            if !dc.is_empty() {
                self.disabled_channels.insert(pid, dc);
            }
            if !ec.is_empty() {
                self.enabled_channels.insert(pid, ec);
            }
            if !st.rename_prefix.is_empty() || !st.rename_suffix.is_empty() {
                self.set_rename(pid, st.rename_prefix, st.rename_suffix);
            }
            if !st.genre_renames.is_empty() {
                self.genre_renames.insert(pid, st.genre_renames);
            }
        }
    }
}
