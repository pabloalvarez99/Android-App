/// Valida UUID v4 (formato: xxxxxxxx-xxxx-4xxx-[89ab]xxx-xxxxxxxxxxxx).
/// No usa la crate `uuid` para mantener las dependencias mínimas.
pub fn is_valid_uuid(s: &str) -> bool {
    let parts: Vec<&str> = s.split('-').collect();
    if parts.len() != 5 { return false; }
    if parts[0].len() != 8  { return false; }
    if parts[1].len() != 4  { return false; }
    if parts[2].len() != 4  { return false; }
    if parts[3].len() != 4  { return false; }
    if parts[4].len() != 12 { return false; }

    // Verificar versión 4 (tercer grupo empieza con '4')
    if parts[2].chars().next() != Some('4') { return false; }

    // Verificar variante (cuarto grupo empieza con 8, 9, a o b)
    let variant = parts[3].chars().next().unwrap_or('0');
    if !"89ab".contains(variant) { return false; }

    // Todos los caracteres deben ser hex o guiones
    s.chars().all(|c| c.is_ascii_hexdigit() || c == '-')
}

/// Valida texto de estado:
/// - No vacío después de trim
/// - Máximo 140 caracteres Unicode (no bytes)
///
/// Devuelve el texto trimmeado si es válido.
pub fn validate_text(text: &str) -> Result<&str, &'static str> {
    let trimmed = text.trim();
    if trimmed.is_empty()            { return Err("text is empty"); }
    if trimmed.chars().count() > 140 { return Err("text exceeds 140 characters"); }
    Ok(trimmed)
}

// ── Tests ──────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn valid_uuid_v4() {
        assert!(is_valid_uuid("550e8400-e29b-41d4-a716-446655440000"));
        assert!(is_valid_uuid("00000000-0000-4000-8000-000000000000"));
        assert!(is_valid_uuid("00000000-0000-4000-9000-000000000000"));
        assert!(is_valid_uuid("00000000-0000-4000-a000-000000000000"));
        assert!(is_valid_uuid("00000000-0000-4000-b000-000000000000"));
    }

    #[test]
    fn invalid_uuid() {
        assert!(!is_valid_uuid("not-a-uuid"));
        assert!(!is_valid_uuid(""));
        assert!(!is_valid_uuid("550e8400-e29b-11d4-a716-446655440000")); // version 1
        assert!(!is_valid_uuid("550e8400-e29b-41d4-c716-446655440000")); // bad variant
        assert!(!is_valid_uuid("550e8400-e29b-41d4-a716"));              // too short
    }

    #[test]
    fn validate_text_ok() {
        assert_eq!(validate_text("hola mundo").unwrap(), "hola mundo");
        assert_eq!(validate_text("  trim me  ").unwrap(), "trim me");
        assert_eq!(validate_text("😊 emoji ok").unwrap(), "😊 emoji ok");
    }

    #[test]
    fn validate_text_empty() {
        assert!(validate_text("").is_err());
        assert!(validate_text("   ").is_err());
    }

    #[test]
    fn validate_text_too_long() {
        let long = "a".repeat(141);
        assert!(validate_text(&long).is_err());
    }

    #[test]
    fn validate_text_exactly_140() {
        let ok = "a".repeat(140);
        assert!(validate_text(&ok).is_ok());
    }

    #[test]
    fn validate_text_140_unicode() {
        // 140 emojis = 140 chars, pero muchos bytes
        let ok: String = "😊".repeat(140);
        assert!(validate_text(&ok).is_ok());
        let too_long: String = "😊".repeat(141);
        assert!(validate_text(&too_long).is_err());
    }
}
