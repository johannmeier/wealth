/*
 * Sorting for server-rendered tables by one criterion at a time.
 *
 * <table data-sort-store="key"> remembers the chosen order in localStorage under that key.
 * <button class="sort-btn" data-sort="isin" [data-sort-type="number"]> in the header sorts by the
 * data-isin attribute of each <tr class="sort-row">; each click cycles ascending -> descending ->
 * server order. data-sort-default="name" names the column the server order is ascending by, so
 * that it is marked as such and its first click sorts descending. A <tr class="sort-child"> (e.g.
 * a collapsible detail row) moves together with the sort-row directly above it. Other rows (coins,
 * totals, "empty" hint) stay below the sorted rows. data-sort-stripe="cls" keeps that class on
 * every second sort-row, for tables that stripe by row group.
 */
(function (root) {
  var collator = typeof Intl !== 'undefined' ? new Intl.Collator(undefined, {sensitivity: 'base'}) : null;

  // sort: {key, dir: 1|-1, number} or null, a/b: plain objects of strings. Empty values go last.
  function compare(a, b, sort) {
    if (!sort) return 0;
    var x = a[sort.key] || '', y = b[sort.key] || '';
    if (x === y) return 0;
    if (x === '') return 1;
    if (y === '') return -1;
    return (sort.number ? parseFloat(x) - parseFloat(y) : collator.compare(x, y)) * sort.dir;
  }

  // Returns the sort order after a header click.
  function toggle(sort, key, number) {
    if (!sort || sort.key !== key) return {key: key, dir: 1, number: number};
    return sort.dir === 1 ? {key: key, dir: -1, number: number} : null;
  }

  if (typeof module !== 'undefined') module.exports = {compare: compare, toggle: toggle};
  if (!root.document) return;

  root.document.querySelectorAll('table[data-sort-store]').forEach(function (table) {
    var storeKey = 'wealth-sort-' + table.dataset.sortStore;
    var body = table.tBodies[0];
    var buttons = Array.prototype.slice.call(table.querySelectorAll('.sort-btn'));
    var original = Array.prototype.slice.call(body.querySelectorAll('tr.sort-row'));
    var groups = new Map(original.map(function (row) {
      var group = [row], next = row.nextElementSibling;
      while (next && next.classList.contains('sort-child')) {
        group.push(next);
        next = next.nextElementSibling;
      }
      return [row, group];
    }));
    var last = original.length ? groups.get(original[original.length - 1]) : null;
    var anchor = last ? last[last.length - 1].nextElementSibling : null;
    var sort = load();
    var serverSort = table.dataset.sortDefault
      ? {key: table.dataset.sortDefault, dir: 1, number: false} : null;

    function load() {
      try {
        var saved = JSON.parse(localStorage.getItem(storeKey));
        return saved && buttons.some(function (b) { return b.dataset.sort === saved.key; }) ? saved : null;
      } catch (e) {
        return null;
      }
    }

    function apply() {
      original.slice()
        .sort(function (a, b) { return compare(a.dataset, b.dataset, sort); })
        .forEach(function (row) {
          groups.get(row).forEach(function (member) { body.insertBefore(member, anchor); });
        });

      var stripe = table.dataset.sortStripe;
      if (stripe) {
        Array.prototype.slice.call(body.querySelectorAll('tr.sort-row'))
          .forEach(function (row, i) { row.classList.toggle(stripe, i % 2 === 1); });
      }

      var shown = sort || serverSort;
      table.querySelectorAll('th[aria-sort]').forEach(function (th) { th.removeAttribute('aria-sort'); });
      buttons.forEach(function (button) {
        var active = shown !== null && shown.key === button.dataset.sort;
        button.querySelector('.sort-mark').textContent = active ? (shown.dir === 1 ? ' ▲' : ' ▼') : '';
        if (active) button.closest('th').setAttribute('aria-sort', shown.dir === 1 ? 'ascending' : 'descending');
      });
    }

    buttons.forEach(function (button) {
      var mark = root.document.createElement('span');
      mark.className = 'sort-mark';
      button.appendChild(mark);
      button.addEventListener('click', function () {
        sort = toggle(sort || serverSort, button.dataset.sort, button.dataset.sortType === 'number');
        localStorage.setItem(storeKey, JSON.stringify(sort));
        apply();
      });
    });

    apply();
  });
})(typeof window !== 'undefined' ? window : {});
