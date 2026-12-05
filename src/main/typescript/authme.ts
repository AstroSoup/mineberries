export type AuthMeFailure = "password_rejected" | "registration_required" | "registration_rejected" |
  "registration_password_contains_nickname" | "registration_password_policy" |
  "manual_authentication_required" | "command_too_early" | "login_rate_limited";
type AuthMeNotice = AuthMeFailure | "login_prompt" | "register_prompt" | "login_confirmed" | "already_logged_in" |
  "session_restored" | "registered";

/** Classify known AuthMe system messages. Never return any of the server's text. */
export function authMeNotice(text: string): AuthMeNotice | undefined {
  const message = text.replace(/§[0-9a-fk-orx]/gi, "").trim().replace(/^\[AuthMe(?:Reloaded)?\]\s*/i, "");
  if (/^(?:Please,?\s+login (?:to the server )?with the command:|Please log in with the command:)\s*\/login(?:\s|$)/i.test(message)) return "login_prompt";
  if (/^Please,?\s+register to the server with the command:\s*\/register(?:\s|$)/i.test(message)) return "register_prompt";
  if (/^(?:Successful login|Successfully logged in|Login successful)[.!]$/i.test(message)) return "login_confirmed";
  if (/^(?:You(?: are|'re) )?already logged in[.!]$/i.test(message)) return "already_logged_in";
  if (/^Logged-in due to Session Reconnection\.$/i.test(message)) return "session_restored";
  if (/^Successfully registered!$/i.test(message)) return "registered";
  if (/^(?:Wrong|Incorrect) password[.!]$/i.test(message)) return "password_rejected";
  if (/^This user isn't registered!$/i.test(message) || /^Only registered users can join the server!/i.test(message)) return "registration_required";
  if (/^You (?:can't|cannot|can not) use your (?:name|nickname|username) as (?:a )?password\b/i.test(message)) {
    return "registration_password_contains_nickname";
  }
  if (/^(?:The chosen password isn't safe\b|Your password is too (?:short|long)\b|Your password contains illegal characters\b|Passwords didn't match\b)/i.test(message)) {
    return "registration_password_policy";
  }
  if (/^(?:In-game registration is disabled!|You have exceeded the maximum number of registrations\b|Too many registrations\b)/i.test(message)) return "registration_rejected";
  if (/^(?:To (?:log in|register) you have to solve a captcha|Wrong captcha\b|Please submit your two-factor authentication code\b|Please confirm your code with \/2fa\b)/i.test(message)) return "manual_authentication_required";
  if (/^You used a command too fast!/i.test(message)) return "command_too_early";
  if (/^You have been temporarily banned for failing to log in/i.test(message)) return "login_rate_limited";
}
