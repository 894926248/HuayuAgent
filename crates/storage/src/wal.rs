//! Experimental V1 JSONL. Offsets are cumulative across whole-batch segment rolls.
use super::*;
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, Seek, SeekFrom, Write};
use std::time::{SystemTime, UNIX_EPOCH};

// On-disk layout specified by blueprint §3.2, not a queue or allocation size.
const SEGMENT_SIZE: u64 = 32 * 1024 * 1024;
#[derive(Serialize, Deserialize)]
pub(super) struct Frame {
    pub plane: Option<AuthzPlane>,
    #[serde(flatten)]
    pub event: EventEnvelope,
}
#[derive(Clone, Copy)]
pub(super) struct Location {
    pub offset: u64,
    pub segment: u64,
    pub bytes: u64,
}

// CRC-32/ISO-HDLC, computed over the canonical frame with crc32 zeroed.
fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = !0u32;
    for b in bytes {
        crc ^= u32::from(*b);
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(crc & 1));
        }
    }
    !crc
}
fn decode(line: &[u8]) -> Result<Frame> {
    if !line.ends_with(b"\n") {
        return Err(Fault::Tail);
    }
    let mut f: Frame = match serde_json::from_slice(line) {
        Ok(f) => f,
        Err(_) => {
            let Ok(v) = serde_json::from_slice::<serde_json::Value>(line) else {
                return Err(Fault::Tail);
            };
            if v["schema_version"] != EventEnvelope::SCHEMA_VERSION {
                return Err(ErrorCode::StorageSchemaMismatch.into());
            }
            return Err(CORRUPT.into());
        }
    };
    let expected = std::mem::take(&mut f.event.crc32);
    let actual = crc32(&serde_json::to_vec(&f)?);
    f.event.crc32 = expected;
    if actual != expected || serde_json::to_vec(&f)? != line[..line.len() - 1] {
        return Err(Fault::Tail);
    }
    if f.plane.is_some() != f.event.mutation.is_some()
        || (f.plane.is_some() && f.event.commit_marker() != CommitMarker::BatchCommit)
    {
        return Err(CORRUPT.into());
    }
    Ok(f)
}
fn segment(dir: &Path, n: u64) -> PathBuf {
    dir.join(format!("segment-{n:04}.jsonl"))
}
fn sync_dir(dir: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(dir)?.sync_all()?;
    #[cfg(not(unix))]
    let _ = dir;
    Ok(())
}
pub(super) fn append(dir: &Path, c: &Cursor, b: EventBatch) -> Result<(Vec<Frame>, Location)> {
    let seq = c.mark.commit_batch_seq.next().map_err(|_| CORRUPT)?;
    let ts_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| ErrorCode::InternalError)?
        .as_millis()
        .try_into()
        .map_err(|_| CORRUPT)?;
    let last = b.remaining.len();
    let mut data = Vec::new();
    let mut frames = Vec::new();
    for (i, payload) in std::iter::once(b.first).chain(b.remaining).enumerate() {
        let batch_pos = if i == last {
            BatchPosition::BatchEnd
        } else {
            BatchPosition::InBatch(i as u64)
        };
        let lease = b.lease.as_ref().filter(|_| i == last);
        let mut frame = Frame {
            plane: lease.map(|l| l.reservation.plane),
            event: EventEnvelope {
                cursor: BatchCursor {
                    scope_id: b.scope_id.clone(),
                    stream_incarnation: c.mark.stream_incarnation,
                    batch_seq: seq,
                    batch_pos,
                },
                seq: EventSeq(c.mark.last_seq.0.checked_add(i as u64 + 1).ok_or(CORRUPT)?),
                mutation: lease.map(|l| MutationStamp {
                    idempotency_key: l.reservation.key.clone(),
                    request_digest: l.reservation.digest,
                    lease_epoch: l.lease_epoch,
                }),
                ts_ms,
                payload,
                crc32: 0,
            },
        };
        frame.event.crc32 = crc32(&serde_json::to_vec(&frame)?);
        serde_json::to_writer(&mut data, &frame)?;
        data.push(b'\n');
        frames.push(frame);
    }
    let len = data.len() as u64;
    let roll =
        c.segment_bytes > 0 && c.segment_bytes.checked_add(len).ok_or(CORRUPT)? > SEGMENT_SIZE;
    let n = c.segment.checked_add(u64::from(roll)).ok_or(CORRUPT)?;
    let start = if roll { 0 } else { c.segment_bytes };
    let loc = Location {
        offset: c.mark.jsonl_offset.checked_add(len).ok_or(CORRUPT)?,
        segment: n,
        bytes: start + len,
    };
    if !dir.try_exists()? {
        fs::create_dir(dir)?;
        sync_dir(dir.parent().ok_or(CORRUPT)?)?;
    }
    let path = segment(dir, n);
    if dir.symlink_metadata()?.is_symlink()
        || (path.try_exists()? && path.symlink_metadata()?.is_symlink())
    {
        return Err(CORRUPT.into());
    }
    let mut file = OpenOptions::new()
        .append(true)
        .create(start == 0)
        .open(path)?;
    if file.metadata()?.len() != start {
        return Err(CORRUPT.into());
    }
    file.write_all(&data)?;
    file.sync_data()?;
    if start == 0 {
        sync_dir(dir)?;
    }
    Ok((frames, loc))
}
fn truncate(path: &Path, at: u64) -> Result<()> {
    eprintln!("storage: preserving uncommitted WAL tail before truncation");
    let mut source = OpenOptions::new().read(true).write(true).open(path)?;
    source.seek(SeekFrom::Start(at))?;
    let backup = path.with_extension("jsonl.corrupt-tail");
    if backup.try_exists()? && backup.symlink_metadata()?.is_symlink() {
        return Err(CORRUPT.into());
    }
    let mut out = OpenOptions::new().append(true).create(true).open(backup)?;
    std::io::copy(&mut source, &mut out)?;
    out.sync_all()?;
    sync_dir(path.parent().ok_or(CORRUPT)?)?;
    source.set_len(at)?;
    source.sync_all()?;
    Ok(())
}

/// Validate the acknowledged prefix as well: never repair within it or skip a gap.
/// Read-only scans stop at the captured MVCC boundary, even during an append.
#[derive(Clone, Copy, PartialEq)]
pub(super) enum Mode {
    Read,
    Verify,
    Recover,
}
pub(super) fn scan(
    dir: &Path,
    c: &Cursor,
    mode: Mode,
    mut visit: impl FnMut(Vec<Frame>, Location) -> Result<()>,
) -> Result<()> {
    let repair = mode == Mode::Recover;
    let target = c.mark.jsonl_offset;
    if !dir.try_exists()? {
        return if target == 0 {
            Ok(())
        } else {
            Err(CORRUPT.into())
        };
    }
    if dir.symlink_metadata()?.is_symlink() {
        return Err(CORRUPT.into());
    }
    let mut files = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path.extension().is_some_and(|s| s == "jsonl") {
            let n = path
                .file_stem()
                .and_then(|s| s.to_str())
                .and_then(|s| s.strip_prefix("segment-"))
                .and_then(|s| s.parse::<u64>().ok())
                .ok_or(CORRUPT)?;
            if !entry.file_type()?.is_file() || path != segment(dir, n) {
                return Err(CORRUPT.into());
            }
            files.push((n, path));
        }
    }
    files.sort_unstable();
    let mut offset = 0;
    let mut batch = BatchSeq(0);
    let mut seq = 0u64;
    let mut matched = target == 0;
    for (index, (n, path)) in files.iter().enumerate() {
        if mode == Mode::Read && offset == target {
            break;
        }
        if *n != index as u64 + 1 {
            return Err(CORRUPT.into());
        }
        let final_file = index + 1 == files.len();
        let file = File::open(path)?;
        let size = file.metadata()?.len();
        if !final_file && size == 0 {
            return Err(CORRUPT.into());
        }
        let mut input = BufReader::new(file);
        let mut line = Vec::new();
        let mut pending = Vec::new();
        let mut bytes = 0;
        let mut start = 0;
        loop {
            if mode == Mode::Read && offset == target {
                break;
            }
            line.clear();
            let len = input.read_until(b'\n', &mut line)? as u64;
            if len == 0 {
                break;
            }
            offset += len;
            bytes += len;
            let f = match decode(&line) {
                Err(Fault::Tail) if repair && matched && final_file && bytes == size => {
                    return truncate(path, start);
                }
                other => other?,
            };
            let e = &f.event;
            let end = e.commit_marker() == CommitMarker::BatchCommit;
            seq = seq.checked_add(1).ok_or(CORRUPT)?;
            if e.cursor.scope_id != c.mark.scope_id
                || e.cursor.stream_incarnation != c.mark.stream_incarnation
                || e.seq.0 != seq
                || !e.cursor.batch_seq.immediately_follows(batch)
                || (!end && e.cursor.batch_pos != BatchPosition::InBatch(pending.len() as u64))
            {
                return Err(CORRUPT.into());
            }
            pending.push(f);
            if end {
                batch = batch.next().map_err(|_| CORRUPT)?;
                if offset == target {
                    if c.mark.commit_batch_seq != batch
                        || c.mark.last_seq.0 != seq
                        || c.segment != *n
                        || c.segment_bytes != bytes
                    {
                        return Err(CORRUPT.into());
                    }
                    matched = true;
                } else if offset > target && !matched {
                    return Err(CORRUPT.into());
                }
                if mode != Mode::Read && offset > target {
                    OpenOptions::new().write(true).open(path)?.sync_data()?;
                }
                if let Err(err) = visit(
                    std::mem::take(&mut pending),
                    Location {
                        offset,
                        segment: *n,
                        bytes,
                    },
                ) {
                    if matches!(err, Fault::Duplicate)
                        && repair
                        && offset > target
                        && final_file
                        && bytes == size
                    {
                        eprintln!("storage: rejecting duplicate BatchCommit");
                        return truncate(path, start);
                    }
                    return Err(err);
                }
                start = bytes;
            }
        }
        if !pending.is_empty() {
            return if repair && matched && final_file {
                truncate(path, start)
            } else {
                Err(CORRUPT.into())
            };
        }
    }
    if !matched {
        return Err(CORRUPT.into());
    }
    Ok(())
}
