export const LANGUAGES = Object.freeze([{ id: "en", label: "English" }]);
export const LANGUAGE_PREFERENCES = Object.freeze(["system", "en"]);
export const PSEUDO_AVAILABLE = false;
export function systemLanguage() { return "en"; }
export function languagePreference() { return "en"; }
export function currentLanguage() { return "en"; }
export function setLanguagePreference() {}
export function t(text) { return typeof text === "string" ? text : String(text ?? ""); }
export function tn(count, one, other) { return count === 1 ? t(one) : t(other); }
export function rich(text) { return t(text); }
export const msg = (text) => text;
export function useLanguage() { return "en"; }
export function formatNumber(v) { return String(v); }
export function formatDate(v) { return String(v); }
export default { t, tn, rich, msg };
