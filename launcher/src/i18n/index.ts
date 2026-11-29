import { ru } from './ru';

export const languages = { ru };
export type Language = keyof typeof languages;

// Текущий язык будет выбираться из настроек, когда появится переключатель.
export const t = languages.ru;
