/*
 * Marks the row the user last worked with and scrolls it into view when the list is shown again,
 * however the user gets back to it (back/cancel link, browser back, navbar).
 *
 * A row is identified by <tr data-id="...">; clicking a menu item or an element with data-remember
 * inside it remembers the row. serverId is the row a redirect asked to highlight, if any.
 * A link with data-highlight-list and data-highlight-id marks that row in the list it leads to.
 * A row also matches the ids listed (space separated) in its data-rows attribute.
 * mark() on the returned object does both for actions that stay on the page.
 * reveal, if given, is called with the row before it is scrolled to, e.g. to expand its group.
 */
function wealthRowHighlight(listKey, serverId, reveal) {
  var storeKey = 'wealth-last-row-' + listKey;

  document.querySelectorAll('tr[data-id]').forEach(function (row) {
    row.addEventListener('click', function (e) {
      if (e.target.closest('.dropdown-item, [data-remember]')) {
        sessionStorage.setItem(storeKey, row.dataset.id);
      }
    });
  });

  document.querySelectorAll('a[data-highlight-list]').forEach(function (link) {
    link.addEventListener('click', function () {
      sessionStorage.setItem('wealth-last-row-' + link.dataset.highlightList, link.dataset.highlightId);
    });
  });

  function highlight(row) {
    document.querySelectorAll('.row-highlight').forEach(function (r) { r.classList.remove('row-highlight'); });
    row.classList.add('row-highlight');
  }

  // pageshow also fires when the browser restores the page from its back/forward cache
  window.addEventListener('pageshow', function () {
    var id = sessionStorage.getItem(storeKey) || serverId;
    sessionStorage.removeItem(storeKey);
    if (!id) return;
    var row = document.querySelector('tr[data-id="' + id + '"], tr[data-rows~="' + id + '"]');
    if (!row) return;
    if (reveal) reveal(row);
    highlight(row);
    row.scrollIntoView({behavior: 'smooth', block: 'center'});
  });

  function remember(id) { sessionStorage.setItem(storeKey, id); }

  // mark: highlights the row right away, e.g. when it is expanded, and remembers it
  return {remember: remember, mark: function (row) { highlight(row); remember(row.dataset.id); }};
}
