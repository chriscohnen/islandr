// Where an ActionMenu opens and how its keys move, without Vue or a DOM, so
// scripts/action-menu.test.mjs can check it.

const GAP = 4;     // between button and menu
const MARGIN = 8;  // to the edge of the screen

/**
 * @param anchor   the button's {left, right, top, bottom} on screen
 * @param menu     the menu's natural {width, height}
 * @param viewport {width, height}
 * @returns {left, top, maxHeight} for a fixed-position menu
 */
export function placeMenu(anchor, menu, viewport) {
  const below = viewport.height - anchor.bottom - GAP - MARGIN;
  const above = anchor.top - GAP - MARGIN;
  const up = menu.height > below && above > below;
  const maxHeight = up ? above : below;
  const left = Math.min(anchor.right, viewport.width - MARGIN) - menu.width;
  return {
    left: Math.max(MARGIN, left),
    top: up ? anchor.top - GAP - Math.min(menu.height, above) : anchor.bottom + GAP,
    maxHeight,
  };
}

/** The entry an arrow, Home or End key leads to; null for any other key. `current` is -1 when none has the focus. */
export function nextItem(key, current, count) {
  switch (key) {
    case "ArrowDown": return (current + 1) % count;
    case "ArrowUp": return current <= 0 ? count - 1 : current - 1;
    case "Home": return 0;
    case "End": return count - 1;
    default: return null;
  }
}

/** The next entry after `current` that starts with `letter`, going round; null when there is none. */
export function itemStartingWith(letter, labels, current) {
  for (let step = 1; step <= labels.length; step++) {
    const i = (current + step + labels.length) % labels.length;
    if (labels[i].toLowerCase().startsWith(letter.toLowerCase())) return i;
  }
  return null;
}
