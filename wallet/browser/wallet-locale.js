const locale = new Intl.Locale(navigator.language).maximize();
export const chinese = locale.language === "zh";
export const traditional = chinese && locale.script === "Hant";
export const interfaceLanguage = chinese ? (traditional ? "zh-Hant" : "zh-Hans") : "en";
