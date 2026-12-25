use thiserror::Error;

/// 支持的最大同时多点触控槽位，超出边界直接报错而不越界崩溃
pub const MAX_TOUCH_SLOTS: usize = 10;

pub const EV_SYN: u16 = 0x00;
pub const EV_KEY: u16 = 0x01;
pub const EV_ABS: u16 = 0x03;

pub const SYN_REPORT: u16 = 0;
pub const BTN_TOUCH: u16 = 0x14a;
pub const ABS_MT_SLOT: u16 = 0x2f;
pub const ABS_MT_POSITION_X: u16 = 0x35;
pub const ABS_MT_POSITION_Y: u16 = 0x36;
pub const ABS_MT_TRACKING_ID: u16 = 0x39;

/// 与 Linux 64 位 `struct input_event` 对齐的精简事件记录（16 字节不含冗余时间字段的线格式）
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct InputEvent {
    pub event_type: u16,
    pub code: u16,
    pub value: i32,
}

impl InputEvent {
    pub const WIRE_BYTES: usize = 8;

    pub const fn new(event_type: u16, code: u16, value: i32) -> Self {
        Self {
            event_type,
            code,
            value,
        }
    }

    pub const fn syn_report() -> Self {
        Self::new(EV_SYN, SYN_REPORT, 0)
    }

    pub fn to_le_bytes(self) -> [u8; Self::WIRE_BYTES] {
        let mut buf = [0u8; Self::WIRE_BYTES];
        buf[0..2].copy_from_slice(&self.event_type.to_le_bytes());
        buf[2..4].copy_from_slice(&self.code.to_le_bytes());
        buf[4..8].copy_from_slice(&self.value.to_le_bytes());
        buf
    }

    pub fn from_le_bytes(buf: [u8; Self::WIRE_BYTES]) -> Self {
        Self {
            event_type: u16::from_le_bytes([buf[0], buf[1]]),
            code: u16::from_le_bytes([buf[2], buf[3]]),
            value: i32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TouchContact {
    pub pointer_id: u32,
    pub x: i32,
    pub y: i32,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum InputProtocolError {
    #[error("触控点数超出槽位上限 {MAX_TOUCH_SLOTS}，拒绝分配 pointer_id={0}")]
    TouchSlotExhausted(u32),
    #[error("输入坐标非法: ({x}, {y})")]
    NegativeCoordinate { x: i32, y: i32 },
    #[error("无效事件流长度: {0}（必须为 8 字节整数倍）")]
    UnalignedWireLength(usize),
}

/// 维护 Linux Multi-Touch Protocol B 槽位状态的编码器：
/// - 保证每个独立 pointer_id 仅更新自身槽位坐标（防止多点坐标互相污染）；
/// - 保证按键按下、抬起与每帧触控结束均严格补发 `SYN_REPORT`；
/// - 显式校验槽位上限，防止任意 pointer_id 直接索引数组引发越界崩溃。
#[derive(Debug, Default)]
pub struct InputEventEncoder {
    active_slots: [Option<u32>; MAX_TOUCH_SLOTS],
    next_tracking_id: i32,
}

impl InputEventEncoder {
    pub fn new() -> Self {
        Self {
            active_slots: [None; MAX_TOUCH_SLOTS],
            next_tracking_id: 1,
        }
    }

    fn allocate_or_find_slot(&mut self, pointer_id: u32) -> Result<(usize, bool), InputProtocolError> {
        if let Some(pos) = self.active_slots.iter().position(|&s| s == Some(pointer_id)) {
            return Ok((pos, false));
        }
        let free = self
            .active_slots
            .iter()
            .position(Option::is_none)
            .ok_or(InputProtocolError::TouchSlotExhausted(pointer_id))?;
        self.active_slots[free] = Some(pointer_id);
        Ok((free, true))
    }

    /// 编码完整多点触控帧：在修改任何槽位状态前先校验全部坐标与去重触点总数，
    /// 保证拒绝异常帧后内部槽位与 Guest 侧保持完全一致。
    pub fn encode_touch_frame(
        &mut self,
        contacts: &[TouchContact],
    ) -> Result<Vec<InputEvent>, InputProtocolError> {
        let mut distinct_ids: Vec<u32> = Vec::with_capacity(contacts.len());
        for c in contacts {
            if c.x < 0 || c.y < 0 {
                return Err(InputProtocolError::NegativeCoordinate { x: c.x, y: c.y });
            }
            if !distinct_ids.contains(&c.pointer_id) {
                if distinct_ids.len() >= MAX_TOUCH_SLOTS {
                    return Err(InputProtocolError::TouchSlotExhausted(c.pointer_id));
                }
                distinct_ids.push(c.pointer_id);
            }
        }
        let had_any = self.active_slots.iter().any(Option::is_some);
        let mut events = Vec::with_capacity(contacts.len() * 4 + 4);

        // 释放本次不再存在的旧触点
        for (slot_idx, slot) in self.active_slots.iter_mut().enumerate() {
            if let Some(pid) = *slot
                && !contacts.iter().any(|c| c.pointer_id == pid)
            {
                *slot = None;
                events.push(InputEvent::new(EV_ABS, ABS_MT_SLOT, slot_idx as i32));
                events.push(InputEvent::new(EV_ABS, ABS_MT_TRACKING_ID, -1));
            }
        }

        // 更新或分配本次活动触点，每个 pointer 独立写入各自坐标
        for contact in contacts {
            let (slot_idx, is_new) = self.allocate_or_find_slot(contact.pointer_id)?;
            events.push(InputEvent::new(EV_ABS, ABS_MT_SLOT, slot_idx as i32));
            if is_new {
                let tid = self.next_tracking_id;
                self.next_tracking_id = self.next_tracking_id.wrapping_add(1).max(1);
                events.push(InputEvent::new(EV_ABS, ABS_MT_TRACKING_ID, tid));
            }
            events.push(InputEvent::new(EV_ABS, ABS_MT_POSITION_X, contact.x));
            events.push(InputEvent::new(EV_ABS, ABS_MT_POSITION_Y, contact.y));
        }

        let has_any = self.active_slots.iter().any(Option::is_some);
        if !had_any && has_any {
            events.push(InputEvent::new(EV_KEY, BTN_TOUCH, 1));
        } else if had_any && !has_any {
            events.push(InputEvent::new(EV_KEY, BTN_TOUCH, 0));
        }

        events.push(InputEvent::syn_report());
        Ok(events)
    }

    /// 编码物理或虚拟按键（严格透传真实 keycode，按下与抬起均附带 `SYN_REPORT`）。
    pub fn encode_key(&self, linux_keycode: u16, pressed: bool) -> [InputEvent; 2] {
        [
            InputEvent::new(EV_KEY, linux_keycode, i32::from(pressed)),
            InputEvent::syn_report(),
        ]
    }

    pub fn serialize_events(events: &[InputEvent]) -> Vec<u8> {
        let mut out = Vec::with_capacity(events.len() * InputEvent::WIRE_BYTES);
        for ev in events {
            out.extend_from_slice(&ev.to_le_bytes());
        }
        out
    }

    pub fn deserialize_events(bytes: &[u8]) -> Result<Vec<InputEvent>, InputProtocolError> {
        let (chunks, remainder) = bytes.as_chunks::<{ InputEvent::WIRE_BYTES }>();
        if !remainder.is_empty() {
            return Err(InputProtocolError::UnalignedWireLength(bytes.len()));
        }
        let mut out = Vec::with_capacity(chunks.len());
        for &arr in chunks {
            out.push(InputEvent::from_le_bytes(arr));
        }
        Ok(out)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn multitouch_keeps_distinct_coordinates_and_handles_large_pointer_ids() {
        let mut enc = InputEventEncoder::new();
        // 使用大数值 pointer_id（例如 Android MotionEvent 常见 > 5 的 ID），不得越界
        let frame = enc
            .encode_touch_frame(&[
                TouchContact {
                    pointer_id: 42,
                    x: 100,
                    y: 200,
                },
                TouchContact {
                    pointer_id: 99,
                    x: 800,
                    y: 900,
                },
            ])
            .unwrap();

        assert_eq!(frame.last(), Some(&InputEvent::syn_report()));
        assert!(frame.contains(&InputEvent::new(EV_ABS, ABS_MT_POSITION_X, 100)));
        assert!(frame.contains(&InputEvent::new(EV_ABS, ABS_MT_POSITION_X, 800)));
        assert!(frame.contains(&InputEvent::new(EV_KEY, BTN_TOUCH, 1)));

        // 释放全部触点后发出 BTN_TOUCH=0 与 SYN_REPORT
        let release = enc.encode_touch_frame(&[]).unwrap();
        assert!(release.contains(&InputEvent::new(EV_ABS, ABS_MT_TRACKING_ID, -1)));
        assert!(release.contains(&InputEvent::new(EV_KEY, BTN_TOUCH, 0)));
        assert_eq!(release.last(), Some(&InputEvent::syn_report()));
    }

    #[test]
    fn key_events_preserve_exact_keycode_and_emit_syn_report() {
        let enc = InputEventEncoder::new();
        let down = enc.encode_key(102, true); // KEY_HOME
        let up = enc.encode_key(102, false);
        assert_eq!(down[0], InputEvent::new(EV_KEY, 102, 1));
        assert_eq!(down[1], InputEvent::syn_report());
        assert_eq!(up[0], InputEvent::new(EV_KEY, 102, 0));
        assert_eq!(up[1], InputEvent::syn_report());

        let wire = InputEventEncoder::serialize_events(&up);
        let decoded = InputEventEncoder::deserialize_events(&wire).unwrap();
        assert_eq!(decoded, up);
    }

    #[test]
    fn rejects_slot_overflow_without_corrupting_prior_touch_state() {
        let mut enc = InputEventEncoder::new();
        // 先建立一个有效触点
        let initial = enc
            .encode_touch_frame(&[TouchContact {
                pointer_id: 7,
                x: 50,
                y: 60,
            }])
            .unwrap();
        assert!(initial.contains(&InputEvent::new(EV_ABS, ABS_MT_TRACKING_ID, 1)));

        // 提交超限帧被拒绝后，原有触点 7 的槽位不得被清空或破坏
        let too_many: Vec<TouchContact> = (100..=100 + MAX_TOUCH_SLOTS as u32)
            .map(|id| TouchContact {
                pointer_id: id,
                x: 10,
                y: 20,
            })
            .collect();
        assert_eq!(
            enc.encode_touch_frame(&too_many),
            Err(InputProtocolError::TouchSlotExhausted(
                100 + MAX_TOUCH_SLOTS as u32
            ))
        );

        // 紧随其后的合法释放帧仍能正确发出触点 7 的 RELEASE (-1) 与 BTN_TOUCH=0
        let release = enc.encode_touch_frame(&[]).unwrap();
        assert!(release.contains(&InputEvent::new(EV_ABS, ABS_MT_TRACKING_ID, -1)));
        assert!(release.contains(&InputEvent::new(EV_KEY, BTN_TOUCH, 0)));

        assert_eq!(
            enc.encode_touch_frame(&[TouchContact {
                pointer_id: 1,
                x: -1,
                y: 0
            }]),
            Err(InputProtocolError::NegativeCoordinate { x: -1, y: 0 })
        );
    }
}
