(() => {
  'use strict';
  const root = document.documentElement;
  const main = document.querySelector('main');
  const nodes = new Map();

  main.addEventListener('click', event => {
    const button = event.target.closest('.thumbnails button[data-image]');
    if (button && event.isTrusted) window.ccOpenImage(button.dataset.image);
  });

  // У вывода команды и каждого фрагмента файла свой владелец. В Markdown
  // различаем блоки кода и таблицы внутри сообщения. Ключи живут только в памяти.
  function blocks(row, index, visit) {
    const counts = new Map();
    for (const el of row.querySelectorAll('details, pre, table')) {
      const owner = el.closest('details')?.dataset.key ?? 'message:' + index;
      const key = owner + ':' + el.tagName + ':' + el.className;
      const part = counts.get(key) || 0;
      counts.set(key, part + 1);
      visit(key + ':' + part, el);
    }
  }

  window.ccHistory = (rows, language, dark, size, font, mono) => {
    const y = window.scrollY;
    const follow = !nodes.size || y + window.innerHeight >= root.scrollHeight - 2;
    const anchor = !follow && document.elementFromPoint(window.innerWidth / 2, 1)?.closest('section');
    const before = anchor && anchor.getBoundingClientRect().top;

    root.lang = language;
    root.classList.toggle('dark', dark);
    root.style.fontSize = size + 'px';
    root.style.setProperty('--ui', JSON.stringify(font) + ', system-ui, sans-serif');
    root.style.setProperty('--mono', JSON.stringify(mono) + ', monospace');

    // Сначала снимаем состояние всех меняющихся узлов, включая перемещённые инструменты.
    const updates = new Map(rows);
    const saved = new Map();
    for (const [index, node] of nodes) {
      if (updates.get(index) === null) continue;
      blocks(node, index, (key, el) => {
        if (el.tagName === 'DETAILS') {
          saved.set(key, {open: el.open, focused: el.querySelector('summary') === document.activeElement});
        } else {
          saved.set(key, {x: el.scrollLeft, y: el.scrollTop});
        }
      });
      if (!updates.has(index)) {
        node.remove();
        nodes.delete(index);
      }
    }
    let next = main.firstElementChild;
    for (const [index, html] of rows) {
      let node = nodes.get(index);
      if (!node) {
        node = document.createElement('section');
        nodes.set(index, node);
        main.insertBefore(node, next);
      }
      if (html !== null) {
        node.innerHTML = html;
        blocks(node, index, (key, el) => {
          const state = saved.get(key);
          if (!state) return;
          if (el.tagName === 'DETAILS') {
            el.open = state.open;
            if (state.focused) el.querySelector('summary').focus({ preventScroll: true });
          } else {
            el.scrollTo(state.x, state.y);
          }
        });
      }
      next = node.nextElementSibling;
    }

    // Когда начало длинной истории уходит за лимит, удерживаем видимое сообщение.
    if (follow) window.scrollTo(0, root.scrollHeight);
    else if (anchor && anchor.isConnected) window.scrollTo(0, y + anchor.getBoundingClientRect().top - before);
    else window.scrollTo(0, y);
  };
})();
