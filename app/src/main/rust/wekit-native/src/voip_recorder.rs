//! Real-time WeChat VoIP call recorder: mixing and encoding half.
//!
//! Capture happens on the Java side: the feature hooks the host's own
//! `AudioRecord.read` / `AudioTrack.write` calls, so the uplink (microphone) and
//! downlink (playback) PCM chunks arrive here already as plain `i16` buffers.
//! Nothing in this module looks for the host's native audio libraries, and no
//! code is patched at runtime.
//!
//! Chunks are timestamped and stored as raw blocks in two temporary files (one
//! per direction). When the call ends the two tracks are aligned on a shared
//! timeline by their timestamps, resampled to a common rate and mixed into a
//! single track, which is finally written as WAV or MP3.

use std::fs::{File, OpenOptions};
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::audio_utils::resample_to;
use crate::{loge, logi};


/// Mixed output sample rate. 24 kHz matches WeChat's own voice pipeline.
const OUTPUT_RATE: u32 = 24_000;
/// A session is closed once neither direction produced a chunk for this long.
const SILENCE_TIMEOUT: Duration = Duration::from_millis(15_000);
/// Chunks larger than this are treated as a hostile/garbage read and dropped.
const MAX_CHUNK_SAMPLES: usize = 24_000;
/// Gain applied to each direction before mixing (sum is clamped afterwards).
const MIX_GAIN: f32 = 0.9;

/// Block kinds.
const KIND_UP: u8 = 0;
const KIND_DOWN: u8 = 1;

static INSTALLED: AtomicBool = AtomicBool::new(false);
static SESSION_SEQ: AtomicU64 = AtomicU64::new(0);
static CONFIG: Mutex<Option<Config>> = Mutex::new(None);
/// Absolute path of the most recently finished recording, published to Java.
static LAST_SAVED: Mutex<Option<String>> = Mutex::new(None);
static CHANNEL: Mutex<Option<Sender<Command>>> = Mutex::new(None);
static WORKER: OnceLock<Mutex<Option<std::thread::JoinHandle<()>>>> = OnceLock::new();
/// Display name of the current call peer. Taken (and cleared) by whichever
/// session finalizes next, so it never leaks into a later, unrelated recording.
static PEER_NAME: Mutex<Option<String>> = Mutex::new(None);
/// Upper bound for the peer part of an output file name, in characters.
const PEER_NAME_MAX_CHARS: usize = 40;

#[derive(Clone)]
struct Config {
    dir: PathBuf,
    format: String,
}

enum Command {
    Block { kind: u8, ts: u64, samples: Vec<i16> },
    Finalize,
}

pub fn install(dir: &str, format: &str) -> bool {
    if INSTALLED.load(Ordering::SeqCst) {
        let config = CONFIG.lock().map(|c| c.clone());
        if let Ok(Some(mut current)) = config {
            current.dir = PathBuf::from(dir);
            current.format = format.to_owned();
            if let Ok(mut slot) = CONFIG.lock() {
                *slot = Some(current);
            }
            return true;
        }
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let _ = (dir, format);
        loge!("voip_recorder: inline hooks are only implemented for aarch64");
        return false;
    }

    #[cfg(target_arch = "aarch64")]
    {
        let dir_path = PathBuf::from(dir);
        if let Err(error) = std::fs::create_dir_all(&dir_path) {
            loge!("voip_recorder: cannot create output directory {dir}: {error}");
            return false;
        }
        if let Ok(mut slot) = CONFIG.lock() {
            *slot = Some(Config {
                dir: dir_path,
                format: format.to_owned(),
            });
        }

        start_worker();

        // The PCM arrives from the Java-side taps (`AudioRecord`/`AudioTrack`),
        // so arming the writer thread is all that is needed here. Host builds
        // 8.0.65-8.0.81 no longer route call audio through `libvoipMain.so`,
        // which is why the native inline hooks are gone.
        INSTALLED.store(true, Ordering::SeqCst);
        logi!("voip_recorder: session armed, PCM is fed by the Java audio taps");
        true
    }
}

pub fn uninstall() -> bool {
    let removed = true;
    if let Ok(mut channel) = CHANNEL.lock() {
        if let Some(sender) = channel.take() {
            let _ = sender.send(Command::Finalize);
        }
    }
    INSTALLED.store(false, Ordering::SeqCst);
    logi!("voip_recorder: uninstalled (clean={removed})");
    removed
}

pub fn is_installed() -> bool {
    INSTALLED.load(Ordering::SeqCst)
}

/// Absolute path of the last finished recording, or an empty string.
pub fn last_saved() -> String {
    LAST_SAVED
        .lock()
        .ok()
        .and_then(|slot| slot.clone())
        .unwrap_or_default()
}

/// Forgets the last saved path, so a later call can be detected again.
pub fn clear_last_saved() {
    if let Ok(mut slot) = LAST_SAVED.lock() {
        *slot = None;
    }
}

/// Sets the peer name used to name the next saved recording.
///
/// An empty result clears any pending name, so a call whose peer could not be
/// resolved falls back to the plain `voip_<time>` scheme.
pub fn set_peer(name: &str) {
    let cleaned = sanitize_peer_name(name);
    if let Ok(mut slot) = PEER_NAME.lock() {
        *slot = if cleaned.is_empty() {
            None
        } else {
            Some(cleaned.clone())
        };
    }
    logi!("voip_recorder: peer name = {cleaned:?}");
}

/// Strips everything illegal or awkward in a file name and caps the length.
/// WeChat nicknames are arbitrary user text, so this stays lossy on purpose.
fn sanitize_peer_name(raw: &str) -> String {
    let mut out = String::new();
    let mut count = 0usize;
    for ch in raw.chars() {
        if count >= PEER_NAME_MAX_CHARS {
            break;
        }
        let forbidden = matches!(ch, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|');
        if ch.is_control() || forbidden {
            out.push('_');
        } else if ch.is_whitespace() {
            out.push(' ');
        } else {
            out.push(ch);
        }
        count += 1;
    }
    let trimmed = out.trim().trim_end_matches(['.', ' ']);
    trimmed.trim().to_owned()
}

/// Closes the current session immediately instead of waiting for silence.
pub fn flush() -> bool {
    match CHANNEL.lock() {
        Ok(channel) => match channel.as_ref() {
            Some(sender) => sender.send(Command::Finalize).is_ok(),
            None => false,
        },
        Err(_) => false,
    }
}

fn start_worker() {
    let slot = WORKER.get_or_init(|| Mutex::new(None));
    let Ok(mut guard) = slot.lock() else {
        return;
    };
    if guard.is_some() {
        return;
    }
    let (sender, receiver) = mpsc::channel();
    if let Ok(mut channel) = CHANNEL.lock() {
        *channel = Some(sender);
    }
    match std::thread::Builder::new()
        .name("wekit-voip-recorder".to_owned())
        .spawn(move || worker_loop(receiver))
    {
        Ok(handle) => *guard = Some(handle),
        Err(error) => loge!("voip_recorder: cannot start writer thread: {error}"),
    }
}

// ---------------------------------------------------------------------------
// Audio thread side
// ---------------------------------------------------------------------------


/// Feeds one PCM block captured on the Java side.
///
/// `kind` is 0 for the microphone (uplink) and 1 for the speaker (downlink);
/// the block is timestamped here, so the mixer can align both directions even
/// when the two streams start at different moments.
pub fn push_pcm(kind: u8, samples: &[i16]) {
    unsafe { push_block(kind, samples.as_ptr(), samples.len()) }
}

unsafe fn push_block(kind: u8, buffer: *const i16, samples: usize) {
    if buffer.is_null() || samples == 0 || samples > MAX_CHUNK_SAMPLES {
        return;
    }
    let Ok(channel) = CHANNEL.lock() else {
        return;
    };
    let Some(sender) = channel.as_ref() else {
        return;
    };
    let chunk = unsafe { std::slice::from_raw_parts(buffer, samples) };
    let _ = sender.send(Command::Block {
        kind,
        ts: now_ns(),
        samples: chunk.to_vec(),
    });
}

fn now_ns() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

// ---------------------------------------------------------------------------
// Writer thread
// ---------------------------------------------------------------------------

struct Session {
    id: String,
    dir: PathBuf,
    format: String,
    files: [PathBuf; 2],
    writers: [Option<BufWriter<File>>; 2],
    first_ts: u64,
    last_ts: u64,
    samples: [u64; 2],
}

impl Session {
    fn begin(dir: &Path, format: &str) -> std::io::Result<Self> {
        std::fs::create_dir_all(dir)?;
        let seq = SESSION_SEQ.fetch_add(1, Ordering::Relaxed);
        let id = format!("{}_{}", now_ns() / 1_000_000, seq);
        let files = [
            dir.join(format!("raw_{id}_up.pcm")),
            dir.join(format!("raw_{id}_down.pcm")),
        ];
        Ok(Self {
            id,
            dir: dir.to_owned(),
            format: format.to_owned(),
            files,
            writers: [None, None],
            first_ts: 0,
            last_ts: 0,
            samples: [0, 0],
        })
    }

    fn write(&mut self, kind: u8, ts: u64, samples: &[i16]) {
        let slot = kind as usize;
        if self.first_ts == 0 {
            self.first_ts = ts;
        }
        self.last_ts = ts;
        self.samples[slot] += samples.len() as u64;

        if self.writers[slot].is_none() {
            let file = match OpenOptions::new()
                .create(true)
                .append(true)
                .open(&self.files[slot])
            {
                Ok(file) => file,
                Err(error) => {
                    loge!("voip_recorder: cannot open {}: {error}", self.files[slot].display());
                    return;
                }
            };
            self.writers[slot] = Some(BufWriter::with_capacity(32 * 1024, file));
        }

        let writer = self.writers[slot].as_mut().unwrap();

        let mut header = [0u8; 12];
        header[..4].copy_from_slice(&(samples.len() as u32).to_le_bytes());
        header[4..].copy_from_slice(&ts.to_le_bytes());
        let mut payload = Vec::with_capacity(samples.len() * 2);
        for sample in samples {
            payload.extend_from_slice(&sample.to_le_bytes());
        }
        if writer.write_all(&header).is_err() || writer.write_all(&payload).is_err() {
            loge!("voip_recorder: writing raw audio failed");
        }
    }

    fn close(&mut self) {
        for writer in self.writers.iter_mut() {
            if let Some(mut writer) = writer.take() {
                let _ = writer.flush();
            }
        }
    }

    fn is_empty(&self) -> bool {
        self.samples.iter().all(|&count| count < 800)
    }
}

fn worker_loop(receiver: Receiver<Command>) {
    let mut session: Option<Session> = None;

    loop {
        match receiver.recv_timeout(Duration::from_millis(500)) {
            Ok(Command::Block { kind, ts, samples }) => {
                let config = CONFIG.lock().ok().and_then(|c| c.clone());
                let Some(config) = config else { continue };

                if session.is_none() {
                    match Session::begin(&config.dir, &config.format) {
                        Ok(started) => {
                            logi!("voip_recorder: session {} started", started.id);
                            session = Some(started);
                        }
                        Err(error) => {
                            loge!("voip_recorder: cannot start session: {error}");
                            continue;
                        }
                    }
                }
                if let Some(current) = session.as_mut() {
                    current.write(kind, ts, &samples);
                }
            }
            Ok(Command::Finalize) => {
                if let Some(mut finished) = session.take() {
                    finished.close();
                    finalize(&mut finished);
                }
            }
            Err(RecvTimeoutError::Timeout) => {
                let idle = match session.as_ref() {
                    Some(current) => now_ns().saturating_sub(current.last_ts) > SILENCE_TIMEOUT.as_nanos() as u64,
                    None => false,
                };
                if idle {
                    if let Some(mut finished) = session.take() {
                        logi!("voip_recorder: session {} idle, finalizing", finished.id);
                        finished.close();
                        finalize(&mut finished);
                    }
                }
            }
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
}

fn finalize(session: &mut Session) {
    let result = build_recording(session);
    for file in session.files.iter() {
        let _ = std::fs::remove_file(file);
    }
    match result {
        Ok(Some(path)) => {
            if let Ok(mut slot) = LAST_SAVED.lock() {
                *slot = Some(path.to_string_lossy().to_string());
            }
            logi!("voip_recorder: saved {}", path.display());
        }
        Ok(None) => logi!("voip_recorder: session {} too short, discarded", session.id),
        Err(error) => loge!("voip_recorder: mixing failed: {error}"),
    }
}

fn build_recording(session: &Session) -> anyhow::Result<Option<PathBuf>> {
    if session.is_empty() {
        return Ok(None);
    }
    if !session.files[KIND_UP as usize].exists() || !session.files[KIND_DOWN as usize].exists() {
        // A one-sided recording is still better than nothing: synthesize an
        // empty counterpart so the mixer can run unchanged.
        for file in session.files.iter() {
            if !file.exists() {
                File::create(file)?;
            }
        }
    }

    let up = scan_raw(&session.files[KIND_UP as usize])?;
    let down = scan_raw(&session.files[KIND_DOWN as usize])?;

    let up_rate = infer_rate(&up);
    let down_rate = infer_rate(&down);
    logi!(
        "voip_recorder: uplink {} samples @{}Hz, downlink {} samples @{}Hz",
        up.samples,
        up_rate,
        down.samples,
        down_rate
    );

    let temp_pcm = session.dir.join(format!(".mix_{}.pcm", session.id));
    {
        let output = BufWriter::with_capacity(64 * 1024, File::create(&temp_pcm)?);
        let mut mixer = Mixer::new(output);
        let base = up.first_ts.min(down.first_ts);
        mix_stream(&session.files[KIND_UP as usize], base, up_rate, &mut mixer)?;
        mix_stream(&session.files[KIND_DOWN as usize], base, down_rate, &mut mixer)?;
        mixer.finish()?;
    }

    let stamp = timestamp_label(now_ns());
    let extension = if session.format == "wav" { "wav" } else { "mp3" };
    let peer = PEER_NAME.lock().ok().and_then(|mut slot| slot.take());
    let stem = match peer.as_deref() {
        Some(name) if !name.is_empty() => format!("{stamp}_{name}"),
        _ => format!("voip_{stamp}"),
    };
    let output = session.dir.join(format!("{stem}.{extension}"));

    let encoded = if extension == "wav" {
        write_wav(&temp_pcm, &output, OUTPUT_RATE)
    } else {
        encode_mp3(&temp_pcm, &output, OUTPUT_RATE, 96)
    };
    let _ = std::fs::remove_file(&temp_pcm);
    if !encoded? {
        return Ok(None);
    }
    Ok(Some(output))
}

struct RawStats {
    samples: u64,
    first_ts: u64,
    last_ts: u64,
    block_total: u64,
    blocks: u64,
}

fn scan_raw(path: &Path) -> anyhow::Result<RawStats> {
    let mut reader = BufReader::with_capacity(32 * 1024, File::open(path)?);
    let mut header = [0u8; 12];
    let mut stats = RawStats {
        samples: 0,
        first_ts: 0,
        last_ts: 0,
        block_total: 0,
        blocks: 0,
    };
    loop {
        match reader.read_exact(&mut header) {
            Ok(()) => {}
            Err(_) => break,
        }
        let count = u32::from_le_bytes([header[0], header[1], header[2], header[3]]) as usize;
        let ts = u64::from_le_bytes([
            header[4], header[5], header[6], header[7], header[8], header[9], header[10], header[11],
        ]);
        if count == 0 || count > MAX_CHUNK_SAMPLES * 4 {
            break;
        }
        if stats.first_ts == 0 {
            stats.first_ts = ts;
        }
        stats.last_ts = ts;
        stats.samples += count as u64;
        stats.block_total += count as u64;
        stats.blocks += 1;
        if reader.seek_relative((count * 2) as i64).is_err() {
            break;
        }
    }
    Ok(stats)
}

fn infer_rate(stats: &RawStats) -> u32 {
    if stats.samples == 0 || stats.blocks == 0 {
        return OUTPUT_RATE;
    }
    let span_ns = stats.last_ts.saturating_sub(stats.first_ts);
    if span_ns > 300_000_000 {
        // Long enough to measure directly; the final block adds ~20 ms.
        let seconds = span_ns as f64 / 1e9 + 0.02;
        let measured = stats.samples as f64 / seconds;
        if let Some(candidate) = nearest_rate(measured) {
            return candidate;
        }
    }
    // Fall back to "one block is one 20 ms period".
    let average_block = stats.block_total as f64 / stats.blocks as f64;
    nearest_rate(average_block * 50.0).unwrap_or(OUTPUT_RATE)
}

fn nearest_rate(value: f64) -> Option<u32> {
    const CANDIDATES: [u32; 6] = [8_000, 12_000, 16_000, 24_000, 32_000, 48_000];
    CANDIDATES
        .into_iter()
        .min_by(|a, b| {
            let da = (*a as f64 - value).abs();
            let db = (*b as f64 - value).abs();
            da.partial_cmp(&db).unwrap_or(std::cmp::Ordering::Equal)
        })
        .filter(|candidate| (*candidate as f64 - value).abs() / (*candidate as f64) < 0.15)
}

struct Mixer<W: Write> {
    output: W,
    base: u64,
    window: Vec<f32>,
    total: u64,
}

impl<W: Write> Mixer<W> {
    fn new(output: W) -> Self {
        Self {
            output,
            base: 0,
            window: Vec::new(),
            total: 0,
        }
    }

    fn add(&mut self, position: u64, samples: &[i16]) {
        let start = position.max(self.base);
        let skip = (start - position) as usize;
        if skip >= samples.len() {
            return;
        }
        let destination = (start - self.base) as usize;
        let needed = destination + samples.len() - skip;
        if self.window.len() < needed {
            self.window.resize(needed, 0.0);
        }
        for (index, sample) in samples[skip..].iter().enumerate() {
            self.window[destination + index] += *sample as f32 * MIX_GAIN;
        }
        self.drain_window(false);
    }

    fn drain_window(&mut self, all: bool) {
        const KEEP: usize = OUTPUT_RATE as usize; // one second of overlap headroom
        let flush_count = if all {
            self.window.len()
        } else if self.window.len() > KEEP {
            self.window.len() - KEEP
        } else {
            0
        };
        if flush_count == 0 {
            return;
        }
        let mut bytes = Vec::with_capacity(flush_count * 2);
        for value in self.window.drain(..flush_count) {
            let sample = value.round().clamp(i16::MIN as f32, i16::MAX as f32) as i16;
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        if self.output.write_all(&bytes).is_err() {
            loge!("voip_recorder: writing mixed audio failed");
        }
        self.base += flush_count as u64;
        self.total += flush_count as u64;
    }

    fn finish(mut self) -> anyhow::Result<u64> {
        self.drain_window(true);
        self.output.flush()?;
        Ok(self.total)
    }
}

fn mix_stream(path: &Path, base_ts: u64, rate: u32, mixer: &mut Mixer<BufWriter<File>>) -> anyhow::Result<()> {
    let mut reader = BufReader::with_capacity(64 * 1024, File::open(path)?);
    let mut header = [0u8; 12];
    let mut payload: Vec<u8> = Vec::new();
    loop {
        match reader.read_exact(&mut header) {
            Ok(()) => {}
            Err(_) => break,
        }
        let count = u32::from_le_bytes([header[0], header[1], header[2], header[3]]) as usize;
        let ts = u64::from_le_bytes([
            header[4], header[5], header[6], header[7], header[8], header[9], header[10], header[11],
        ]);
        if count == 0 || count > MAX_CHUNK_SAMPLES * 4 {
            break;
        }
        payload.resize(count * 2, 0);
        if reader.read_exact(&mut payload).is_err() {
            break;
        }
        let mut samples = Vec::with_capacity(count);
        for pair in payload.chunks_exact(2) {
            samples.push(i16::from_le_bytes([pair[0], pair[1]]));
        }
        let resampled = resample_to(&samples, rate, OUTPUT_RATE);
        let offset = ts.saturating_sub(base_ts) as u128 * OUTPUT_RATE as u128 / 1_000_000_000;
        mixer.add(offset as u64, &resampled);
    }
    Ok(())
}

fn write_wav(pcm_path: &Path, output_path: &Path, rate: u32) -> anyhow::Result<bool> {
    let mut input = BufReader::with_capacity(64 * 1024, File::open(pcm_path)?);
    let data_len = input.get_ref().metadata()?.len();
    let mut output = BufWriter::with_capacity(64 * 1024, File::create(output_path)?);
    let byte_rate = rate * 2;
    let mut header = Vec::with_capacity(44);
    header.extend_from_slice(b"RIFF");
    header.extend_from_slice(&((data_len as u32) + 36).to_le_bytes());
    header.extend_from_slice(b"WAVEfmt ");
    header.extend_from_slice(&16u32.to_le_bytes());
    header.extend_from_slice(&1u16.to_le_bytes());
    header.extend_from_slice(&1u16.to_le_bytes());
    header.extend_from_slice(&rate.to_le_bytes());
    header.extend_from_slice(&byte_rate.to_le_bytes());
    header.extend_from_slice(&2u16.to_le_bytes());
    header.extend_from_slice(&16u16.to_le_bytes());
    header.extend_from_slice(b"data");
    header.extend_from_slice(&(data_len as u32).to_le_bytes());
    output.write_all(&header)?;
    std::io::copy(&mut input, &mut output)?;
    output.flush()?;
    Ok(true)
}

fn builder_error(err: mp3lame_encoder::BuildError) -> anyhow::Error {
    anyhow::anyhow!("libmp3lame rejected the encoder configuration: {err:?}")
}

fn encode_mp3(pcm_path: &Path, output_path: &Path, rate: u32, bitrate: i32) -> anyhow::Result<bool> {
    use mp3lame_encoder::{Bitrate, Builder, FlushNoGap, MonoPcm, Quality};

    let bitrate = match bitrate {
        64 => Bitrate::Kbps64,
        96 => Bitrate::Kbps96,
        128 => Bitrate::Kbps128,
        160 => Bitrate::Kbps160,
        192 => Bitrate::Kbps192,
        256 => Bitrate::Kbps256,
        320 => Bitrate::Kbps320,
        _ => Bitrate::Kbps96,
    };

    let Some(mut builder) = Builder::new() else {
        return Ok(false);
    };
    builder
        .set_num_channels(1)
        .map_err(builder_error)?;
    builder.set_sample_rate(rate).map_err(builder_error)?;
    builder.set_brate(bitrate).map_err(builder_error)?;
    builder.set_quality(Quality::Best).map_err(builder_error)?;
    let mut encoder = builder.build().map_err(builder_error)?;

    let mut input = BufReader::with_capacity(64 * 1024, File::open(pcm_path)?);
    let mut output = BufWriter::with_capacity(64 * 1024, File::create(output_path)?);
    let mut bytes = vec![0u8; 96_000 * 2];
    loop {
        let read = input.read(&mut bytes)?;
        if read == 0 {
            break;
        }
        let usable = read - (read % 2);
        let samples: Vec<i16> = bytes[..usable]
            .chunks_exact(2)
            .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
            .collect();
        let mut buffer =
            Vec::with_capacity(mp3lame_encoder::max_required_buffer_size(samples.len()));
        let encoded = encoder
            .encode(MonoPcm(&samples), buffer.spare_capacity_mut())
            .map_err(|err| anyhow::anyhow!("libmp3lame encode failed: {err:?}"))?;
        unsafe { buffer.set_len(encoded) };
        output.write_all(&buffer)?;
    }

    let mut buffer = Vec::with_capacity(mp3lame_encoder::max_required_buffer_size(0) + 7200);
    let flushed = encoder
        .flush::<FlushNoGap>(buffer.spare_capacity_mut())
        .map_err(|err| anyhow::anyhow!("libmp3lame flush failed: {err:?}"))?;
    unsafe { buffer.set_len(flushed) };
    output.write_all(&buffer)?;
    output.flush()?;
    Ok(true)
}

/// Formats a nanosecond UNIX timestamp as the local (UTC+8) `yyyyMMdd_HHmmss`.
fn timestamp_label(ns: u64) -> String {
    let seconds = (ns / 1_000_000_000) as i64 + 8 * 3600;
    let days = seconds.div_euclid(86_400);
    let seconds_of_day = seconds.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    format!(
        "{year:04}{month:02}{day:02}_{:02}{:02}{:02}",
        seconds_of_day / 3600,
        (seconds_of_day % 3600) / 60,
        seconds_of_day % 60
    )
}

fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn mix_places_streams_on_a_shared_timeline() {
        let mut output = Vec::new();
        {
            let mut mixer = Mixer::new(&mut output);
            mixer.add(0, &[1000, 1000, 1000]);
            mixer.add(1, &[500, 500]);
            mixer.finish().unwrap();
        }
        let samples: Vec<i16> = output
            .chunks_exact(2)
            .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
            .collect();
        assert_eq!(samples.len(), 3);
        assert_eq!(samples[0], 900);
        assert_eq!(samples[1], 900 + 450);
    }

    #[test]
    fn peer_name_is_sanitized_for_file_names() {
        assert_eq!(sanitize_peer_name("  张三  "), "张三");
        assert_eq!(sanitize_peer_name("a/b:\\c"), "a_b__c");
        assert_eq!(sanitize_peer_name(""), "");
        assert_eq!(sanitize_peer_name("...."), "");
        let long = "名".repeat(100);
        assert_eq!(
            sanitize_peer_name(&long).chars().count(),
            PEER_NAME_MAX_CHARS
        );
    }

    #[test]
    fn timestamp_label_matches_utc_plus_eight() {
        // 2026-12-31T00:00:00Z -> 2026-12-31 08:00:00 local
        let ns = 1_798_675_200u64 * 1_000_000_000;
        assert_eq!(timestamp_label(ns), "20261231_080000");
    }
}
