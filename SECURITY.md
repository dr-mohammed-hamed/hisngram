# Security Policy — HisnGram (Puregram)

## 🛡️ Supported Versions

We release patches and security improvements for the latest active release branch:

| Version | Supported |
| :--- | :---: |
| 13.x (Latest) | ✅ Yes |
| < 13.0 | ❌ No |

---

## 🚨 Reporting a Vulnerability

As a hardened, family-safe Telegram client, security and anti-circumvention are foundational to HisnGram. If you discover a vulnerability, please report it **responsibly and privately**.

### What Qualifies as a Security / Policy Vulnerability?
1. **Safety Gate Bypass**: Any method permitting access to adult, NSFW, scam, or prohibited content past `ChannelAccessGate`.
2. **Zero-Byte Download Interception Leak**: Any scenario where prohibited media files or video chunks buffer or download to the device disk.
3. **Session Sentinel Circumvention**: Unauthorized Telegram Web sessions remaining active or Web OTP codes leaking past redaction.
4. **Secret Chat / Cryptographic Breaches**: Flaws impacting Telegram's MTProto encryption or local SQLite storage security.
5. **Credential / Key Leaks**: Any hardcoded tokens or secrets.

---

### How to Report Privately

> [!CAUTION]
> **Do NOT file a public issue for sensitive vulnerabilities or bypass exploits.**

Please submit your report through one of the following private channels:
1. **GitHub Private Vulnerability Reporting (Preferred)**:  
   Navigate to the [Security Advisories tab](https://github.com/dr-mohammed-hamed/puregram/security/advisories/new) and click **"Report a vulnerability"**.
2. **Direct Contact**:  
   Contact the core maintainers via Telegram: [@hisn_org](https://t.me/hisn_org) or email `hisn.guard@pm.me`.

### What to Include in Your Report
- Clear steps to reproduce the issue (proof of concept).
- Affected version and device model.
- Impact assessment (e.g., circumvention mechanism, data exposure).
- Suggested fix (if you have one).

### Our Commitment
- We will acknowledge receipt of your report within **48 hours**.
- We will investigate and provide a timeline for a security patch.
- We will coordinate public disclosure only **after** a patched version is published.
