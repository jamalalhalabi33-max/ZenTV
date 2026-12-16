use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::Path;
use std::sync::{Mutex, OnceLock};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NativeChannel {
    pub id: String,
    pub name: String,
    pub logo_url: Option<String>,
    pub group_title: String,
    pub stream_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NativeCategorySummary {
    pub category_name: String,
    pub channel_count: usize,
}

#[derive(Default)]
struct PlaylistData {
    channels: Vec<NativeChannel>,
    categories: Vec<NativeCategorySummary>,
    category_map: HashMap<String, Vec<usize>>,
}

static DATA_STORE: OnceLock<Mutex<HashMap<String, PlaylistData>>> = OnceLock::new();

fn get_store() -> &'static Mutex<HashMap<String, PlaylistData>> {
    DATA_STORE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn get_store_counts() -> (usize, usize) {
    let store = get_store().lock().unwrap();
    let mut total_channels = 0;
    let mut total_categories = 0;
    for data in store.values() {
        total_channels += data.channels.len();
        total_categories += data.categories.len();
    }
    (total_channels, total_categories)
}

pub fn shrink_data_store_capacity() {
    let mut store = get_store().lock().unwrap();
    for data in store.values_mut() {
        data.channels.shrink_to_fit();
        data.categories.shrink_to_fit();
        data.category_map.shrink_to_fit();
    }
    store.shrink_to_fit();
}

pub fn clear_playlist(playlist_id: &str) {
    let mut store = get_store().lock().unwrap();
    store.remove(playlist_id);
}

pub fn insert_channels(playlist_id: &str, channels: Vec<NativeChannel>) {
    let mut category_counts: HashMap<String, usize> = HashMap::new();
    let mut category_map: HashMap<String, Vec<usize>> = HashMap::new();

    for (idx, ch) in channels.iter().enumerate() {
        let cat = if ch.group_title.is_empty() {
            "General".to_string()
        } else {
            ch.group_title.clone()
        };
        *category_counts.entry(cat.clone()).or_insert(0) += 1;
        category_map.entry(cat).or_default().push(idx);
    }

    let mut categories: Vec<NativeCategorySummary> = category_counts
        .into_iter()
        .map(|(category_name, channel_count)| NativeCategorySummary {
            category_name,
            channel_count,
        })
        .collect();
    categories.sort_by(|a, b| a.category_name.cmp(&b.category_name));

    let data = PlaylistData {
        channels,
        categories,
        category_map,
    };

    let mut store = get_store().lock().unwrap();
    store.insert(playlist_id.to_string(), data);
}

pub fn insert_packed_channels(playlist_id: &str, packed: &[u8]) -> usize {
    if packed.len() < 4 {
        return 0;
    }
    let count = u32::from_be_bytes([packed[0], packed[1], packed[2], packed[3]]) as usize;
    if count == 0 {
        return 0;
    }

    let mut channels = Vec::with_capacity(count);
    let mut pos = 4usize;

    for _ in 0..count {
        if pos + 4 > packed.len() {
            break;
        }
        let read_str = |pos: &mut usize| -> String {
            if *pos + 4 > packed.len() {
                return String::new();
            }
            let len = u32::from_be_bytes([
                packed[*pos],
                packed[*pos + 1],
                packed[*pos + 2],
                packed[*pos + 3],
            ]) as usize;
            *pos += 4;
            if *pos + len > packed.len() {
                return String::new();
            }
            let s = std::str::from_utf8(&packed[*pos..*pos + len]).unwrap_or("");
            *pos += len;
            s.to_string()
        };

        let id = read_str(&mut pos);
        let name = read_str(&mut pos);
        let logo = read_str(&mut pos);
        let group = read_str(&mut pos);
        let url = read_str(&mut pos);

        channels.push(NativeChannel {
            id,
            name,
            logo_url: if logo.is_empty() { None } else { Some(logo) },
            group_title: group,
            stream_url: url,
        });
    }

    let len = channels.len();
    insert_channels(playlist_id, channels);
    len
}

pub fn get_categories(playlist_id: &str) -> Vec<NativeCategorySummary> {
    let store = get_store().lock().unwrap();
    store
        .get(playlist_id)
        .map(|d| d.categories.clone())
        .unwrap_or_default()
}

pub fn query_channels(
    playlist_id: &str,
    category: &str,
    query: &str,
    offset: usize,
    limit: usize,
) -> (Vec<NativeChannel>, usize) {
    let store = get_store().lock().unwrap();
    let Some(data) = store.get(playlist_id) else {
        return (Vec::new(), 0);
    };

    let target_indices: Vec<usize> = if category.is_empty() || category == "All" {
        (0..data.channels.len()).collect()
    } else if let Some(indices) = data.category_map.get(category) {
        indices.clone()
    } else {
        Vec::new()
    };

    let filtered_indices: Vec<usize> = if query.is_empty() {
        target_indices
    } else {
        let q_lower = query.to_lowercase();
        target_indices
            .into_iter()
            .filter(|&idx| data.channels[idx].name.to_lowercase().contains(&q_lower))
            .collect()
    };

    let total_matches = filtered_indices.len();
    let page: Vec<NativeChannel> = filtered_indices
        .into_iter()
        .skip(offset)
        .take(limit)
        .map(|idx| data.channels[idx].clone())
        .collect();

    (page, total_matches)
}

const BINARY_MAGIC: &[u8; 4] = b"ZENC";
const BINARY_VERSION: u16 = 1;

pub fn save_binary_cache(playlist_id: &str, path: &str) -> bool {
    let store = get_store().lock().unwrap();
    let Some(data) = store.get(playlist_id) else {
        return false;
    };

    let tmp_path = format!("{path}.tmp");
    let file = match File::create(&tmp_path) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut writer = BufWriter::new(file);

    let write_ok = (|| -> std::io::Result<()> {
        writer.write_all(BINARY_MAGIC)?;
        writer.write_all(&BINARY_VERSION.to_be_bytes())?;
        writer.write_all(&(data.channels.len() as u32).to_be_bytes())?;

        for ch in &data.channels {
            let write_str = |w: &mut BufWriter<File>, s: &str| -> std::io::Result<()> {
                let bytes = s.as_bytes();
                w.write_all(&(bytes.len() as u32).to_be_bytes())?;
                w.write_all(bytes)?;
                Ok(())
            };

            write_str(&mut writer, &ch.id)?;
            write_str(&mut writer, &ch.name)?;
            write_str(&mut writer, ch.logo_url.as_deref().unwrap_or(""))?;
            write_str(&mut writer, &ch.group_title)?;
            write_str(&mut writer, &ch.stream_url)?;
        }
        writer.flush()?;
        Ok(())
    })();

    if write_ok.is_ok() {
        std::fs::rename(tmp_path, path).is_ok()
    } else {
        let _ = std::fs::remove_file(tmp_path);
        false
    }
}

pub fn load_binary_cache(playlist_id: &str, path: &str) -> bool {
    if !Path::new(path).exists() {
        return false;
    }
    let file = match File::open(path) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut reader = BufReader::new(file);

    let read_result = (|| -> std::io::Result<Vec<NativeChannel>> {
        let mut magic = [0u8; 4];
        reader.read_exact(&mut magic)?;
        if &magic != BINARY_MAGIC {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "Bad magic",
            ));
        }

        let mut ver_bytes = [0u8; 2];
        reader.read_exact(&mut ver_bytes)?;
        let _version = u16::from_be_bytes(ver_bytes);

        let mut count_bytes = [0u8; 4];
        reader.read_exact(&mut count_bytes)?;
        let count = u32::from_be_bytes(count_bytes) as usize;

        let mut channels = Vec::with_capacity(count);

        let read_str = |r: &mut BufReader<File>| -> std::io::Result<String> {
            let mut len_b = [0u8; 4];
            r.read_exact(&mut len_b)?;
            let len = u32::from_be_bytes(len_b) as usize;
            let mut buf = vec![0u8; len];
            r.read_exact(&mut buf)?;
            Ok(String::from_utf8(buf).unwrap_or_default())
        };

        for _ in 0..count {
            let id = read_str(&mut reader)?;
            let name = read_str(&mut reader)?;
            let logo = read_str(&mut reader)?;
            let group = read_str(&mut reader)?;
            let url = read_str(&mut reader)?;

            channels.push(NativeChannel {
                id,
                name,
                logo_url: if logo.is_empty() { None } else { Some(logo) },
                group_title: group,
                stream_url: url,
            });
        }

        Ok(channels)
    })();

    match read_result {
        Ok(channels) => {
            insert_channels(playlist_id, channels);
            true
        }
        Err(_) => false,
    }
}
