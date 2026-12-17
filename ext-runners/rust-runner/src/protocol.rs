//! RVRP v1 binary-frame protocol codec (10-byte big-endian header + UTF-8 JSON payload).

use std::io::{self, ErrorKind, Read, Write};

pub const MAGIC: [u8; 4] = *b"RVRP";
pub const VERSION_1: u8 = 1;
pub const HEADER_BYTES: usize = 10;
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;
const INLINE_WRITE_STACK_BYTES: usize = 4096;

pub const TYPE_REQ_CALL: u8 = 1;
pub const TYPE_RESP_CALL: u8 = 2;
pub const TYPE_PING: u8 = 3;
pub const TYPE_PONG: u8 = 4;
pub const TYPE_ERROR: u8 = 255;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub msg_type: u8,
    pub payload: Vec<u8>,
}

/// Reusable buffered RVRP v1 frame reader that coalesces header + payload into a single `read()`
/// syscall on the common path while supporting fragmented reads, pipelined/sticky frames, and
/// large payloads up to `MAX_FRAME_BYTES`.
pub struct FrameReader {
    buf: Vec<u8>,
    pos: usize,
    filled: usize,
}

impl FrameReader {
    pub fn with_capacity(capacity: usize) -> Self {
        Self {
            buf: vec![0u8; capacity.max(HEADER_BYTES * 4)],
            pos: 0,
            filled: 0,
        }
    }

    /// Reads one RVRP v1 frame. Returns `Ok(None)` on clean EOF before the first header byte.
    pub fn read_frame<R: Read>(&mut self, reader: &mut R) -> io::Result<Option<Frame>> {
        while self.filled - self.pos < HEADER_BYTES {
            self.compact();
            match read_interrupt_safe(reader, &mut self.buf[self.filled..])? {
                0 if self.filled == 0 => return Ok(None),
                0 => {
                    return Err(io::Error::new(
                        ErrorKind::UnexpectedEof,
                        "truncated RVRP header",
                    ));
                }
                n => self.filled += n,
            }
        }

        let header = &self.buf[self.pos..self.pos + HEADER_BYTES];
        let (msg_type, payload_len) = parse_header(header)?;
        self.pos += HEADER_BYTES;

        let mut payload = vec![0u8; payload_len];
        if payload_len > 0 {
            let buffered = self.filled - self.pos;
            let to_copy = buffered.min(payload_len);
            if to_copy > 0 {
                payload[..to_copy].copy_from_slice(&self.buf[self.pos..self.pos + to_copy]);
                self.pos += to_copy;
            }
            if to_copy < payload_len {
                read_exact_interrupt_safe(reader, &mut payload[to_copy..])?;
            }
        }

        if self.pos == self.filled {
            self.pos = 0;
            self.filled = 0;
        }
        Ok(Some(Frame { msg_type, payload }))
    }

    fn compact(&mut self) {
        if self.pos == 0 {
            return;
        }
        let remaining = self.filled - self.pos;
        if remaining > 0 {
            self.buf.copy_within(self.pos..self.filled, 0);
        }
        self.pos = 0;
        self.filled = remaining;
    }
}

/// Reads a single RVRP v1 frame. Returns `Ok(None)` on clean EOF before the first header byte.
pub fn read_frame<R: Read>(reader: &mut R) -> io::Result<Option<Frame>> {
    let mut header = [0u8; HEADER_BYTES];
    let mut read_so_far = 0usize;
    while read_so_far < HEADER_BYTES {
        match read_interrupt_safe(reader, &mut header[read_so_far..])? {
            0 if read_so_far == 0 => return Ok(None),
            0 => {
                return Err(io::Error::new(
                    ErrorKind::UnexpectedEof,
                    "truncated RVRP header",
                ));
            }
            n => read_so_far += n,
        }
    }

    let (msg_type, payload_len) = parse_header(&header)?;
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        read_exact_interrupt_safe(reader, &mut payload)?;
    }
    Ok(Some(Frame { msg_type, payload }))
}

/// Writes a single RVRP v1 frame in a single contiguous `write_all` call using a reusable buffer,
/// preventing split header/body TCP packets under `TCP_NODELAY`.
pub fn write_frame_buffered<W: Write>(
    writer: &mut W,
    msg_type: u8,
    payload: &[u8],
    out_buf: &mut Vec<u8>,
) -> io::Result<()> {
    if payload.len() > MAX_FRAME_BYTES {
        return Err(io::Error::new(
            ErrorKind::InvalidInput,
            format!(
                "RVRP payload length {} exceeds max {}",
                payload.len(),
                MAX_FRAME_BYTES
            ),
        ));
    }
    let total = HEADER_BYTES + payload.len();
    out_buf.clear();
    out_buf.reserve(total);
    out_buf.extend_from_slice(&MAGIC);
    out_buf.push(VERSION_1);
    out_buf.push(msg_type);
    out_buf.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out_buf.extend_from_slice(payload);
    writer.write_all(out_buf)?;
    writer.flush()
}

/// Writes a single RVRP v1 frame and flushes the stream in one contiguous write when possible.
pub fn write_frame<W: Write>(writer: &mut W, msg_type: u8, payload: &[u8]) -> io::Result<()> {
    if payload.len() > MAX_FRAME_BYTES {
        return Err(io::Error::new(
            ErrorKind::InvalidInput,
            format!(
                "RVRP payload length {} exceeds max {}",
                payload.len(),
                MAX_FRAME_BYTES
            ),
        ));
    }
    let total = HEADER_BYTES + payload.len();
    if total <= INLINE_WRITE_STACK_BYTES {
        let mut stack = [0u8; INLINE_WRITE_STACK_BYTES];
        encode_header(&mut stack[..HEADER_BYTES], msg_type, payload.len());
        stack[HEADER_BYTES..total].copy_from_slice(payload);
        writer.write_all(&stack[..total])?;
        return writer.flush();
    }
    let mut out_buf = Vec::with_capacity(total);
    write_frame_buffered(writer, msg_type, payload, &mut out_buf)
}

fn encode_header(dst: &mut [u8], msg_type: u8, payload_len: usize) {
    dst[0..4].copy_from_slice(&MAGIC);
    dst[4] = VERSION_1;
    dst[5] = msg_type;
    dst[6..10].copy_from_slice(&(payload_len as u32).to_be_bytes());
}

fn parse_header(header: &[u8]) -> io::Result<(u8, usize)> {
    if header[0..4] != MAGIC {
        return Err(io::Error::new(
            ErrorKind::InvalidData,
            "invalid RVRP magic bytes",
        ));
    }
    if header[4] != VERSION_1 {
        return Err(io::Error::new(
            ErrorKind::InvalidData,
            format!("unsupported RVRP version: {}", header[4]),
        ));
    }
    let msg_type = header[5];
    let payload_len = u32::from_be_bytes([header[6], header[7], header[8], header[9]]) as usize;
    if payload_len > MAX_FRAME_BYTES {
        return Err(io::Error::new(
            ErrorKind::InvalidData,
            format!(
                "RVRP payload length {} exceeds max {}",
                payload_len, MAX_FRAME_BYTES
            ),
        ));
    }
    Ok((msg_type, payload_len))
}

fn read_interrupt_safe<R: Read>(reader: &mut R, dst: &mut [u8]) -> io::Result<usize> {
    loop {
        match reader.read(dst) {
            Err(ref err) if err.kind() == ErrorKind::Interrupted => continue,
            other => return other,
        }
    }
}

fn read_exact_interrupt_safe<R: Read>(reader: &mut R, mut dst: &mut [u8]) -> io::Result<()> {
    while !dst.is_empty() {
        match read_interrupt_safe(reader, dst)? {
            0 => {
                return Err(io::Error::new(
                    ErrorKind::UnexpectedEof,
                    "truncated RVRP payload",
                ));
            }
            n => {
                let rest = dst;
                dst = &mut rest[n..];
            }
        }
    }
    Ok(())
}
