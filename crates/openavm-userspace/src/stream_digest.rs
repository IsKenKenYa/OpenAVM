// SPDX-License-Identifier: AGPL-3.0-only
use sha2::{Digest, Sha256};
use std::io::{self, Read};

/// Share only the scratch buffer across files, never the hash state.
pub(crate) struct FileDigest {
    buffer: Vec<u8>,
}

impl FileDigest {
    pub(crate) fn new() -> Self {
        Self {
            buffer: vec![0; 256 * 1024],
        }
    }

    pub(crate) fn sha256(&mut self, mut reader: impl Read) -> io::Result<[u8; 32]> {
        let mut hash = Sha256::new();
        loop {
            match reader.read(&mut self.buffer) {
                Ok(0) => return Ok(hash.finalize().into()),
                Ok(n) => hash.update(&self.buffer[..n]),
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err) => return Err(err),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Failure(Option<io::ErrorKind>);

    impl Read for Failure {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            match self.0.take() {
                Some(kind) => Err(kind.into()),
                None => Ok(0),
            }
        }
    }

    #[test]
    fn retries_interruptions_and_hashes_short_reads() -> io::Result<()> {
        let reader = Failure(Some(io::ErrorKind::Interrupted));
        let input = (&b"a"[..]).chain(reader).chain(&b"bc"[..]);
        assert_eq!(
            FileDigest::new().sha256(input)?[..],
            Sha256::digest(b"abc")[..]
        );
        Ok(())
    }

    #[test]
    fn failed_file_does_not_contaminate_the_next_file() -> io::Result<()> {
        let mut digest = FileDigest::new();
        let input = (&b"partial"[..]).chain(Failure(Some(io::ErrorKind::InvalidData)));
        assert!(matches!(digest.sha256(input), Err(e) if e.kind() == io::ErrorKind::InvalidData));
        let data = vec![7; 256 * 1024 + 1];
        assert_eq!(digest.sha256(&data[..])?[..], Sha256::digest(&data)[..]);
        assert_eq!(digest.sha256(io::empty())?[..], Sha256::digest([])[..]);
        Ok(())
    }
}
