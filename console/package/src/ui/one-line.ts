/**
 * Text another party wrote, with every run of blanks as one space: enough of them would push its
 * words to the start of a wrapped row, where a line of the page's own begins. Beside the blanks
 * Unicode calls spaces there are letters and a symbol that draw nothing, and characters that take
 * no room and could stand between two blanks. One of those beside a letter or an emoji is kept.
 * `ankka leaves` folds the same ones (`LeavesCommand.oneLine`).
 */
const Blank = "\\s\\p{Z}\\u115F\\u1160\\u2800\\u3164\\uFFA0";
const NoRoom = "\\u034F\\u17B4\\u17B5\\u180B-\\u180F\\u200C\\u200D\\uFE00-\\uFE0F\\u{E0100}-\\u{E01EF}";
const Blanks = new RegExp(`[${Blank}][${Blank}${NoRoom}]*`, "gu");

export const oneLine = (text: string): string => text.replace(Blanks, " ");
