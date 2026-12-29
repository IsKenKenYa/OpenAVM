// SPDX-License-Identifier: AGPL-3.0-only
//! Adapter to the unprivileged, offline Fuchsia SELinux policy engine.
include!("sids.rs");
include!("bytes.rs");
pub mod ffi;
#[allow(dead_code, unused_imports)]
mod policy;
use policy::{AccessVector, Policy, SecurityContext};

pub struct Database(Policy);

impl Database {
    pub fn parse(bytes: &[u8]) -> Result<Self, String> {
        let policy = Policy::parse(bytes).map_err(|e| format!("policy parse: {e}"))?;
        policy
            .validate()
            .map_err(|e| format!("policy validation: {e}"))?;
        Ok(Self(policy))
    }

    fn context(&self, label: &str) -> Result<SecurityContext, String> {
        if label.is_empty() || label.len() > 4096 || label.contains('\0') {
            return Err("invalid context field".into());
        }
        let context = self
            .0
            .parse_security_context(label.into())
            .map_err(|e| e.to_string())?;
        self.0
            .validate_security_context(&context)
            .map_err(|e| e.to_string())?;
        Ok(context)
    }

    pub fn permits(
        &self,
        src: &str,
        dst: &str,
        kind: &str,
        permission: &str,
    ) -> Result<bool, String> {
        for item in [kind, permission] {
            if item.is_empty() || item.len() > 4096 || item.contains('\0') {
                return Err("invalid or absent query field".into());
            }
        }
        let p = &self.0;
        let s = self.context(src).map_err(|e| format!("source: {e}"))?;
        let t = self.context(dst).map_err(|e| format!("target: {e}"))?;
        let c = p
            .classes()
            .get_by_name(kind.as_bytes())
            .ok_or("unknown class")?;
        let id = p
            .find_permission_id_by_name(c, permission)
            .ok_or("unknown permission")?;
        let requested = AccessVector::from(id);
        let decision = p.compute_access_decision(&s, &t, c);
        Ok(requested != AccessVector::NONE && (decision.allow & requested) == requested)
    }
}
