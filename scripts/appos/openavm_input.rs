// SPDX-License-Identifier: AGPL-3.0-only
//! The authenticated AppOS socket carries evdev input and, in the opposite
//! direction, complete frames from this instance's non-secure display.

use super::{connect, send_header, InputBatches};
use crate::evdev::{self, Event, Input};
use crate::gfxwire::{self, Header, Record};
use std::io::Read;
use std::os::fd::AsRawFd;
use std::os::unix::net::{UnixDatagram, UnixStream};
use std::sync::{Arc, OnceLock};

#[path = "openavm_input_rules.rs"]
mod rules;
pub(crate) use rules::PREFIX;

// Each instance owns a kernel process. No second listener or guest-visible fd.
static DISPLAY: OnceLock<(UnixStream, UnixDatagram)> = OnceLock::new();

pub(crate) fn display() -> Option<&'static (UnixStream, UnixDatagram)> {
    DISPLAY.get()
}

pub(crate) fn attach(input: &Arc<Input>, name: &str) -> Result<(), String> {
    if !rules::valid_name(name) {
        return Err("invalid channel name".into());
    }
    // AppOS connect() requires SO_PEERCRED.uid == getuid().
    let stream = connect(name).map_err(|e| format!("connect errno {e}"))?;
    let header = Header {
        kind: gfxwire::KIND_CONTROL,
        arg: u64::from(std::process::id()),
    };
    // Reuse gfxhost's SCM_RIGHTS handshake. NDK buffer handles must be
    // received as whole messages, separately from the evdev byte stream.
    let (buffers, peer) = UnixDatagram::pair().map_err(|e| format!("buffer socket: {e}"))?;
    send_header(&stream, header, Some(peer.as_raw_fd()))
        .map_err(|e| format!("header errno {e}"))?;
    let display = stream.try_clone().map_err(|e| format!("display fd: {e}"))?;
    DISPLAY
        .set((display, buffers))
        .map_err(|_| "display already bound")?;
    let input = Arc::clone(input);
    std::thread::Builder::new()
        .name("openavm-touch".into())
        .spawn(move || {
            let mut active = [None; rules::SLOTS];
            if let Err(error) = receive(stream, &input, &mut active) {
                eprintln!("appos-kernel: touch channel closed: {error}");
            }
            release(&input, &active);
        })
        .map_err(|e| format!("start reader: {e}"))?;
    eprintln!("appos-kernel: touch channel attached");
    Ok(())
}

fn receive(
    mut stream: UnixStream,
    input: &Input,
    active: &mut rules::Contacts,
) -> Result<(), String> {
    let mut batches = InputBatches::default();
    let mut bytes = [0; gfxwire::RECORD_SIZE];
    let mut pending = 0;
    let mut tap = rules::KeyTap::default();
    let mut seen = false;
    loop {
        stream.read_exact(&mut bytes).map_err(|e| e.to_string())?;
        let r = Record::decode(&bytes).ok_or("invalid record")?;
        if tap.pending() || r.a >> 32 == u64::from(evdev::GPIO_KEYS) {
            if pending != 0 || r.ty != gfxwire::REC_INPUT || r.c != 0 {
                return Err("invalid Guest key record".into());
            }
            if let Some(code) = tap.push(r.a, r.b)? {
                for value in [1, 0] {
                    let events = [
                        Event {
                            ty: evdev::EV_KEY,
                            code,
                            value,
                        },
                        Event {
                            ty: evdev::EV_SYN,
                            code: evdev::SYN_REPORT,
                            value: 0,
                        },
                    ];
                    if !input.inject(evdev::GPIO_KEYS, &events) {
                        return Err("Guest gpio-keys missing".into());
                    }
                }
                match code {
                    rules::POWER => eprintln!("appos-kernel: Guest power key queued"),
                    rules::WAKEUP => eprintln!("appos-kernel: Guest wake key queued"),
                    _ => eprintln!("appos-kernel: Guest navigation key queued"),
                }
            }
            continue;
        }
        pending += 1;
        if pending > rules::MAX_EVENTS
            || r.ty != gfxwire::REC_INPUT
            || r.a >> 32 != u64::from(evdev::TOUCH)
            || r.b != r.b as i32 as i64 as u64
            || r.c != 0
        {
            return Err("invalid touch record".into());
        }
        if let Some((index, batch)) = batches.push(r.a, r.b) {
            if !rules::update(active, batch.iter().map(|e| (e.ty, e.code, e.value))) {
                return Err("invalid touch report".into());
            }
            if !input.inject(index, &batch) {
                return Err("touch device missing".into());
            }
            if !seen {
                eprintln!("appos-kernel: touch report queued");
                seen = true;
            }
            pending = 0;
        }
    }
}

// The socket can disappear without ACTION_CANCEL, e.g. if the host is killed.
fn release(input: &Input, active: &rules::Contacts) {
    let mut batch = Vec::new();
    for (slot, contact) in active.iter().enumerate() {
        if contact.is_some() {
            batch.push(Event {
                ty: evdev::EV_ABS,
                code: rules::SLOT,
                value: slot as i32,
            });
            batch.push(Event {
                ty: evdev::EV_ABS,
                code: rules::TRACKING,
                value: -1,
            });
        }
    }
    if !batch.is_empty() {
        batch.push(Event {
            ty: evdev::EV_SYN,
            code: evdev::SYN_REPORT,
            value: 0,
        });
        if !input.inject(evdev::TOUCH, &batch) {
            eprintln!("appos-kernel: missing touch device during cancellation");
        }
    }
}
