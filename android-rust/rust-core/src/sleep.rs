#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SleepMode {
    Off,
    Countdown,
    EndOfTrack,
}

impl SleepMode {
    pub fn as_str(&self) -> &'static str {
        match self {
            SleepMode::Off => "off",
            SleepMode::Countdown => "countdown",
            SleepMode::EndOfTrack => "end_of_track",
        }
    }
}

#[derive(Debug, Clone)]
pub struct SleepStatus {
    pub mode: SleepMode,
    pub remaining_sec: u64,
    pub volume_scale: f32,
    pub should_pause: bool,
}

impl SleepStatus {
    pub fn to_json_string(&self) -> String {
        format!(
            "{{\"mode\":\"{}\",\"remainingSec\":{},\"volumeScale\":{:.3},\"shouldPause\":{}}}",
            self.mode.as_str(),
            self.remaining_sec,
            self.volume_scale,
            self.should_pause
        )
    }
}

pub struct SleepTimer {
    mode: SleepMode,
    ends_at_ms: u64,
}

impl Default for SleepTimer {
    fn default() -> Self {
        Self::new()
    }
}

impl SleepTimer {
    pub fn new() -> Self {
        Self {
            mode: SleepMode::Off,
            ends_at_ms: 0,
        }
    }

    pub fn set_minutes(&mut self, minutes: u32, now_ms: u64) {
        if minutes == 0 {
            self.cancel();
            return;
        }
        self.mode = SleepMode::Countdown;
        self.ends_at_ms = now_ms.saturating_add((minutes as u64) * 60_000);
    }

    pub fn set_end_of_track(&mut self) {
        self.mode = SleepMode::EndOfTrack;
        self.ends_at_ms = 0;
    }

    pub fn cancel(&mut self) {
        self.mode = SleepMode::Off;
        self.ends_at_ms = 0;
    }

    pub fn on_track_ended(&mut self) -> bool {
        if self.mode == SleepMode::EndOfTrack {
            self.cancel();
            return true;
        }
        false
    }

    pub fn tick(&mut self, now_ms: u64) -> SleepStatus {
        match self.mode {
            SleepMode::Off => SleepStatus {
                mode: SleepMode::Off,
                remaining_sec: 0,
                volume_scale: 1.0,
                should_pause: false,
            },
            SleepMode::EndOfTrack => SleepStatus {
                mode: SleepMode::EndOfTrack,
                remaining_sec: 0,
                volume_scale: 1.0,
                should_pause: false,
            },
            SleepMode::Countdown => {
                if now_ms >= self.ends_at_ms {
                    self.cancel();
                    return SleepStatus {
                        mode: SleepMode::Off,
                        remaining_sec: 0,
                        volume_scale: 1.0,
                        should_pause: true,
                    };
                }
                let rem_ms = self.ends_at_ms - now_ms;
                let rem_sec = (rem_ms + 999) / 1000;
                let volume_scale = if rem_ms <= 5_000 {
                    (rem_ms as f32 / 5_000.0).clamp(0.05, 1.0)
                } else {
                    1.0
                };
                SleepStatus {
                    mode: SleepMode::Countdown,
                    remaining_sec: rem_sec,
                    volume_scale,
                    should_pause: false,
                }
            }
        }
    }
}
