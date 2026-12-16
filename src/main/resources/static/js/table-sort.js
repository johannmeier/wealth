/*
 * Sorting for server-rendered tables by one criterion at a time.
 *
 * <table data-sort-store="key"> remembers the chosen order in localStorage under that key.
 * <button class="sort-btn" data-sort="isin" [data-sort-type="number"]> in the header sorts by the
 * data-isin attribute of each <tr class="sort-row">; each click cycles ascending -> descending ->
 * server order. Rows without the class (coins, totals, "empty" hint) stay below the sorted rows.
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
    var anchor = original.length ? original[original.length - 1].nextElementSibling : null;
    var sort = load();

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
        .forEach(function (row) { body.insertBefore(row, anchor); });

      table.querySelectorAll('th[aria-sort]').forEach(function (th) { th.removeAttribute('aria-sort'); });
      buttons.forEach(function (button) {
        var active = sort !== null && sort.key === button.dataset.sort;
        button.querySelector('.sort-mark').textContent = active ? (sort.dir === 1 ? ' ▲' : ' ▼') : '';
        if (active) button.closest('th').setAttribute('aria-sort', sort.dir === 1 ? 'ascending' : 'descending');
      });
    }

    buttons.forEach(function (button) {
      var mark = root.document.createElement('span');
      mark.className = 'sort-mark';
      button.appendChild(mark);
      button.addEventListener('click', function () {
        sort = toggle(sort, button.dataset.sort, button.dataset.sortType === 'number');
        localStorage.setItem(storeKey, JSON.stringify(sort));
        apply();
      });
    });

    apply();
  });
})(typeof window !== 'undefined' ? window : {});
