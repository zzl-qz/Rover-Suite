//! RVRP v1 binary-frame protocol codec (10-byte big-endian header + UTF-8 JSON payload).

use std::io::{self, ErrorKind, Read, Write};

pub const MAGIC: [u8; 4] = *b"RVRP";
pub const VERSION_1: u8 = 1;
pub const HEADER_BYTES: usize = 10;
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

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

/// Reads a single RVRP v1 frame. Returns `Ok(None)` on clean EOF before the first header byte.
pub fn read_frame<R: Read>(reader: &mut R) -> io::Result<Option<Frame>> {
    let mut header = [0u8; HEADER_BYTES];
    let mut read_so_far = 0usize;
    while read_so_far < HEADER_BYTES {
        match reader.read(&mut header[read_so_far..])? {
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
            format!("RVRP payload length {} exceeds max {}", payload_len, MAX_FRAME_BYTES),
        ));
    }

    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        reader.read_exact(&mut payload)?;
    }
    Ok(Some(Frame { msg_type, payload }))
}

/// Writes a single RVRP v1 frame and flushes the stream.
pub fn write_frame<W: Write>(writer: &mut W, msg_type: u8, payload: &[u8]) -> io::Result<()> {
    if payload.len() > MAX_FRAME_BYTES {
        return Err(io::Error::new(
            ErrorKind::InvalidInput,
            format!("RVRP payload length {} exceeds max {}", payload.len(), MAX_FRAME_BYTES),
        ));
    }
    let mut header = [0u8; HEADER_BYTES];
    header[0..4].copy_from_slice(&MAGIC);
    header[4] = VERSION_1;
    header[5] = msg_type;
    header[6..10].copy_from_slice(&(payload.len() as u32).to_be_bytes());
    writer.write_all(&header)?;
    if !payload.is_empty() {
        writer.write_all(payload)?;
    }
    writer.flush()
}
