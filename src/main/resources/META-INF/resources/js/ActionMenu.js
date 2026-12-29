import { defineComponent } from "vue";
import { Icon } from "/js/Icons.js";
import { placeMenu, nextItem, itemStartingWith } from "/js/actionMenuLogic.js";

let lastId = 0;

/**
 * The "⋯" button at the end of a table row and the menu behind it: what a row
 * offers besides its one main action. Opened by click, tap or keyboard, never
 * by hovering.
 *
 *   <ActionMenu :label="t('users.more_actions', { name })" :groups="menuFor(u)"
 *               @select="(key) => runAction(key, u)" />
 *
 * `groups` is a list of { label?, items }, divided by a line; an item is
 * { key, label, icon, to?, danger? }. One with `to` is a real link (opens in a
 * new tab like any other), the rest are reported through `select`.
 *
 * The menu hangs on <body>: inside the row it would be cut off by scrolling
 * tables and fade along with the row of a disabled user.
 */
export default defineComponent({
  name: "ActionMenu",
  components: { Icon },
  inheritAttrs: false, // class and style belong to the button, not to the menu on <body>
  props: {
    label: { type: String, required: true },
    groups: { type: Array, required: true },
  },
  emits: ["select"],
  data() {
    return { open: false, place: null, id: "action-menu-" + ++lastId };
  },
  computed: {
    style() {
      // Invisible for the one frame in which it is measured.
      if (!this.place) return { left: "0", top: "0", visibility: "hidden" };
      return { left: this.place.left + "px", top: this.place.top + "px", maxHeight: this.place.maxHeight + "px" };
    },
  },
  beforeUnmount() {
    this.close(false);
  },
  methods: {
    entries() {
      return [...this.$refs.menu.querySelectorAll('[role="menuitem"]')];
    },
    focusEntry(i) {
      this.entries()[i]?.focus({ preventScroll: true });
    },
    onButtonClick(evt) {
      if (this.open) return this.close(true);
      // detail 0 = pressed by keyboard: start on the first entry. With mouse or
      // finger nothing is highlighted before the user points at it.
      this.show(evt.detail === 0 ? 0 : null);
    },
    onButtonKey(evt) {
      if (this.open || (evt.key !== "ArrowDown" && evt.key !== "ArrowUp")) return;
      evt.preventDefault();
      this.show(evt.key === "ArrowDown" ? 0 : -1);
    },
    /** @param entry index to focus, -1 for the last one, null for none */
    show(entry) {
      this.open = true;
      this.place = null;
      this._openedAt = null;
      this.$nextTick(() => {
        const menu = this.$refs.menu;
        if (!menu) return;
        const button = this.$refs.button.getBoundingClientRect();
        this._openedAt = button.top + ":" + button.left;
        this.place = placeMenu(button,
          { width: menu.offsetWidth, height: menu.offsetHeight },
          { width: document.documentElement.clientWidth, height: window.innerHeight });
        this.$nextTick(() => {
          if (!this.open) return;
          if (entry === null) menu.focus({ preventScroll: true });
          else this.focusEntry(entry < 0 ? this.entries().length - 1 : entry);
        });
      });
      this._outside = (evt) => {
        const inside = this.$refs.menu?.contains(evt.target) || this.$refs.button?.contains(evt.target);
        if (!inside) this.close(false);
      };
      // Scrolling closes the menu once its button has moved away from it. The
      // event alone says little: one from before the click may still be on its
      // way, and the menu itself can scroll.
      this._moved = () => {
        const button = this.$refs.button?.getBoundingClientRect();
        if (button && this._openedAt && this._openedAt !== button.top + ":" + button.left) this.close(false);
      };
      document.addEventListener("pointerdown", this._outside, true);
      window.addEventListener("scroll", this._moved, true);
      this._resized = () => this.close(false);
      window.addEventListener("resize", this._resized);
    },
    close(backToButton) {
      if (!this.open) return;
      this.open = false;
      document.removeEventListener("pointerdown", this._outside, true);
      window.removeEventListener("scroll", this._moved, true);
      window.removeEventListener("resize", this._resized);
      // Before anything else opens, so a dialog hands the focus back here.
      if (backToButton) this.$refs.button?.focus({ preventScroll: true });
    },
    onMenuKey(evt) {
      if (evt.key === "Escape") {
        evt.preventDefault();
        evt.stopPropagation();
        return this.close(true);
      }
      // From the button, so Tab goes on in the row and not at the end of the page.
      if (evt.key === "Tab") return this.close(true);
      const entries = this.entries();
      const current = entries.indexOf(document.activeElement);
      let next = nextItem(evt.key, current, entries.length);
      if (next === null && evt.key.length === 1 && evt.key !== " " && !evt.ctrlKey && !evt.metaKey && !evt.altKey) {
        next = itemStartingWith(evt.key, entries.map((e) => e.textContent.trim()), current);
      }
      if (next === null) return;
      evt.preventDefault();
      this.focusEntry(next);
    },
    choose(item) {
      this.close(true);
      this.$emit("select", item.key);
    },
  },
  template: `
    <button ref="button" type="button" class="btn btn-ghost btn-sm btn-icon" v-bind="$attrs" aria-haspopup="menu"
            :aria-expanded="open ? 'true' : 'false'" :aria-controls="open ? id : null"
            :aria-label="label" :title="label" @click="onButtonClick" @keydown="onButtonKey">
      <Icon name="more" :size="16" />
    </button>
    <teleport to="body">
      <div v-if="open" ref="menu" :id="id" class="menu" role="menu" tabindex="-1" :aria-label="label"
           :style="style" @keydown="onMenuKey">
        <template v-for="(group, g) in groups" :key="g">
          <div v-if="g > 0" class="menu-separator" role="separator"></div>
          <div role="group" :aria-label="group.label || null">
            <div v-if="group.label" class="menu-label" aria-hidden="true">{{ group.label }}</div>
            <template v-for="item in group.items" :key="item.key">
              <router-link v-if="item.to" :to="item.to" role="menuitem" tabindex="-1" class="menu-item"
                           @click="close(false)">
                <Icon :name="item.icon" :size="15" />{{ item.label }}
              </router-link>
              <button v-else type="button" role="menuitem" tabindex="-1"
                      :class="['menu-item', item.danger ? 'menu-item-danger' : '']" @click="choose(item)">
                <Icon :name="item.icon" :size="15" />{{ item.label }}
              </button>
            </template>
          </div>
        </template>
      </div>
    </teleport>
  `,
});
