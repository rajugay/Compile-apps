// The pm.* sandbox of the APIs tab (Postman-like). Runs once per send; the engine then runs the pre-request scripts,
// sends, and runs the test scripts in the same runtime, so variables set by one script are seen by the next.
// Go gives __go (helpers) and calls __init, __begin, __end, __setSent, __setResponse and __state.
(function (G) {
  'use strict';
  var go = G.__go;
  G.__go = undefined;

  var input = null;
  var tests = [];
  var changes = { environment: {}, collection: {}, globals: {} };
  var changeOrder = [];
  var next = { set: false, value: null };
  var timers = [];
  var reqData = null;

  // ---- helpers ----

  function str(v) {
    if (v === undefined || v === null) return '';
    if (typeof v === 'string') return v;
    if (typeof v === 'object') { try { return JSON.stringify(v); } catch (e) { return String(v); } }
    return String(v);
  }

  function show(v) {
    if (typeof v === 'string') return "'" + (v.length > 200 ? v.slice(0, 200) + '…' : v) + "'";
    if (v === undefined) return 'undefined';
    if (typeof v === 'function') return '[Function' + (v.name ? ': ' + v.name : '') + ']';
    if (v instanceof RegExp) return String(v);
    if (v && v.__isResponse) return 'response';
    try {
      var s = JSON.stringify(v);
      if (s === undefined) return String(v);
      return s.length > 200 ? s.slice(0, 200) + '…' : s;
    } catch (e) { return String(v); }
  }

  function typeOf(v) {
    if (v === null) return 'null';
    if (Array.isArray(v)) return 'array';
    if (v instanceof RegExp) return 'regexp';
    if (v instanceof Date) return 'date';
    if (v instanceof Error) return 'error';
    return typeof v;
  }

  function deepEq(a, b) {
    if (a === b) return true;
    if (typeof a === 'number' && typeof b === 'number' && isNaN(a) && isNaN(b)) return true;
    if (a === null || b === null || typeof a !== 'object' || typeof b !== 'object') return false;
    if (a instanceof Date && b instanceof Date) return a.getTime() === b.getTime();
    if (Array.isArray(a) !== Array.isArray(b)) return false;
    var ka = Object.keys(a), kb = Object.keys(b);
    if (ka.length !== kb.length) return false;
    for (var i = 0; i < ka.length; i++) {
      if (!Object.prototype.hasOwnProperty.call(b, ka[i]) || !deepEq(a[ka[i]], b[ka[i]])) return false;
    }
    return true;
  }

  function getPath(obj, path) {
    var parts = String(path).replace(/\[(\w+)\]/g, '.$1').replace(/^\./, '').split('.');
    var cur = obj;
    for (var i = 0; i < parts.length; i++) {
      if (cur === null || cur === undefined || typeof cur !== 'object' || !(parts[i] in cur)) return { found: false };
      cur = cur[parts[i]];
    }
    return { found: true, value: cur };
  }

  function dyn(n) {
    switch (n) {
      case '$guid': case '$randomUUID': return go.uuid();
      case '$timestamp': return String(Math.floor(Date.now() / 1000));
      case '$isoTimestamp': return new Date().toISOString();
      case '$randomInt': return String(Math.floor(Math.random() * 1001));
      case '$randomAlphaNumeric': return 'abcdefghijklmnopqrstuvwxyz0123456789'.charAt(Math.floor(Math.random() * 36));
      case '$randomBoolean': return String(Math.random() < 0.5);
    }
    return undefined;
  }

  function replaceVars(text, look) {
    text = str(text);
    for (var round = 0; round < 10 && text.indexOf('{{') >= 0; round++) {
      var changed = false;
      text = text.replace(/\{\{\s*([^{}]+?)\s*\}\}/g, function (m, name) {
        var v = name.charAt(0) === '$' ? dyn(name) : undefined;
        if (v === undefined) v = look(name);
        if (v === undefined) return m;
        v = str(v);
        if (v !== m) changed = true;
        return v;
      });
      if (!changed) break;
    }
    return text;
  }

  // ---- variables ----

  function VarScope(name, list, track) {
    this._name = name;
    this._vals = Object.create(null);
    this._keys = [];
    this._track = track;
    if (Array.isArray(list)) {
      for (var i = 0; i < list.length; i++) this._put(list[i].key, list[i].value);
    } else if (list && typeof list === 'object') {
      for (var k in list) this._put(k, list[k]);
    }
  }
  VarScope.prototype._put = function (k, v) {
    k = String(k);
    if (!(k in this._vals)) this._keys.push(k);
    this._vals[k] = v;
  };
  VarScope.prototype._record = function (k, v) {
    if (!this._track) return;
    var c = changes[this._name];
    c[k] = v === null ? null : str(v);
    changeOrder.push([this._name, k]);
  };
  VarScope.prototype.get = function (k) { k = String(k); return k in this._vals ? this._vals[k] : undefined; };
  VarScope.prototype.has = function (k) { return String(k) in this._vals; };
  VarScope.prototype.set = function (k, v) {
    if (k === undefined || k === null) throw new TypeError('set: give a variable name');
    k = String(k);
    this._put(k, v);
    this._record(k, v);
  };
  VarScope.prototype.unset = function (k) {
    k = String(k);
    if (!(k in this._vals)) return;
    delete this._vals[k];
    this._keys = this._keys.filter(function (x) { return x !== k; });
    this._record(k, null);
  };
  VarScope.prototype.clear = function () {
    var keys = this._keys.slice();
    for (var i = 0; i < keys.length; i++) this.unset(keys[i]);
  };
  VarScope.prototype.toObject = function () {
    var o = {};
    for (var i = 0; i < this._keys.length; i++) o[this._keys[i]] = this._vals[this._keys[i]];
    return o;
  };
  VarScope.prototype.toJSON = VarScope.prototype.toObject;
  VarScope.prototype.replaceIn = function (s) {
    var self = this;
    return replaceVars(s, function (k) { return self.get(k); });
  };
  VarScope.prototype._list = function () {
    var out = [];
    for (var i = 0; i < this._keys.length; i++) out.push({ key: this._keys[i], value: str(this._vals[this._keys[i]]) });
    return out;
  };

  var S = {};

  function lookupAll(k) {
    var order = [S.runtime, S.data, S.environment, S.collection, S.globals];
    for (var i = 0; i < order.length; i++) if (order[i].has(k)) return order[i].get(k);
    return undefined;
  }

  // ---- property lists (headers, query, form) over the request's own rows ----

  function PropList(rows, ci, readonly) {
    this._rows = rows; // function returning the array of {key, value, on}
    this._ci = ci;
    this._ro = readonly;
  }
  PropList.prototype._same = function (a, b) {
    return this._ci ? String(a).toLowerCase() === String(b).toLowerCase() : String(a) === String(b);
  };
  PropList.prototype._on = function () { return this._rows().filter(function (r) { return r.on !== false; }); };
  PropList.prototype._item = function (x, v) {
    if (typeof x === 'string' && v === undefined) {
      var i = x.indexOf(':');
      if (this._ci && i > 0) return { key: x.slice(0, i).trim(), value: x.slice(i + 1).trim(), on: true };
      var j = x.indexOf('=');
      if (j > 0) return { key: x.slice(0, j), value: x.slice(j + 1), on: true };
      return { key: x, value: '', on: true };
    }
    if (typeof x === 'string') return { key: x, value: str(v), on: true };
    return { key: String(x.key), value: str(x.value), on: x.disabled !== true };
  };
  PropList.prototype._check = function () { if (this._ro) throw new TypeError('this list can only be read here'); };
  PropList.prototype.get = function (k) {
    var r = this._on();
    for (var i = 0; i < r.length; i++) if (this._same(r[i].key, k)) return r[i].value;
    return undefined;
  };
  PropList.prototype.one = function (k) {
    var r = this._on();
    for (var i = 0; i < r.length; i++) if (this._same(r[i].key, k)) return { key: r[i].key, value: r[i].value };
    return undefined;
  };
  PropList.prototype.has = function (k, v) {
    var r = this._on();
    for (var i = 0; i < r.length; i++) {
      if (this._same(r[i].key, k) && (v === undefined || r[i].value === str(v))) return true;
    }
    return false;
  };
  PropList.prototype.add = function (x, v) { this._check(); this._rows().push(this._item(x, v)); };
  PropList.prototype.append = PropList.prototype.add;
  PropList.prototype.upsert = function (x, v) {
    this._check();
    var it = this._item(x, v), rows = this._rows();
    for (var i = 0; i < rows.length; i++) {
      if (this._same(rows[i].key, it.key)) { rows[i].value = it.value; rows[i].on = true; return; }
    }
    rows.push(it);
  };
  PropList.prototype.remove = function (k) {
    this._check();
    var self = this, rows = this._rows();
    var keep = rows.filter(function (r) {
      if (typeof k === 'function') return !k({ key: r.key, value: r.value });
      return !self._same(r.key, typeof k === 'object' && k ? k.key : k);
    });
    rows.length = 0;
    for (var i = 0; i < keep.length; i++) rows.push(keep[i]);
  };
  PropList.prototype.clear = function () { this._check(); this._rows().length = 0; };
  PropList.prototype.all = function () { return this._on().map(function (r) { return { key: r.key, value: r.value }; }); };
  PropList.prototype.toObject = function () {
    var o = {}, r = this._on();
    for (var i = 0; i < r.length; i++) o[this._ci ? r[i].key.toLowerCase() : r[i].key] = r[i].value;
    return o;
  };
  PropList.prototype.toJSON = PropList.prototype.all;
  PropList.prototype.count = function () { return this._on().length; };
  PropList.prototype.idx = function (i) { return this.all()[i]; };
  PropList.prototype.each = function (fn) { this.all().forEach(fn); };
  PropList.prototype.map = function (fn) { return this.all().map(fn); };
  PropList.prototype.filter = function (fn) { return this.all().filter(fn); };
  PropList.prototype.find = function (fn) { return this.all().filter(fn)[0]; };
  PropList.prototype.toString = function () {
    return this.all().map(this._ci ? function (r) { return r.key + ': ' + r.value; } : function (r) { return r.key + '=' + r.value; })
      .join(this._ci ? '\n' : '&');
  };

  // ---- request ----

  function splitQuery(q) {
    var out = [];
    if (!q) return out;
    q.split('&').forEach(function (p) {
      if (p === '') return;
      var i = p.indexOf('=');
      out.push(i < 0 ? { key: p, value: '', on: true } : { key: p.slice(0, i), value: p.slice(i + 1), on: true });
    });
    return out;
  }

  function Url(d) {
    this._d = d;
    this.query = new PropList(function () { return d.params; }, false);
  }
  Url.prototype.toString = function () {
    var base = str(this._d.url), q = this.query.all().map(function (p) { return p.key + '=' + p.value; }).join('&');
    if (!q) return base;
    return base + (base.indexOf('?') >= 0 ? '&' : '?') + q;
  };
  Url.prototype.toJSON = Url.prototype.toString;
  Url.prototype.getRaw = Url.prototype.toString;
  Url.prototype.update = function (s) {
    s = str(s);
    var h = s.indexOf('#');
    if (h >= 0) s = s.slice(0, h);
    var i = s.indexOf('?');
    var d = this._d;
    d.url = i < 0 ? s : s.slice(0, i);
    d.params.length = 0;
    if (i >= 0) splitQuery(s.slice(i + 1)).forEach(function (p) { d.params.push(p); });
  };
  Url.prototype._parts = function () {
    var s = this.toString(), proto = '', rest = s, m = /^([a-zA-Z][a-zA-Z0-9+.-]*):\/\//.exec(s);
    if (m) { proto = m[1]; rest = s.slice(m[0].length); }
    var cut = rest.search(/[\/?#]/), hostPort = cut < 0 ? rest : rest.slice(0, cut), after = cut < 0 ? '' : rest.slice(cut);
    var qi = after.indexOf('?'), path = qi < 0 ? after : after.slice(0, qi), query = qi < 0 ? '' : after.slice(qi + 1);
    var port = '', host = hostPort, pm = /:(\d+)$/.exec(hostPort);
    if (pm) { port = pm[1]; host = hostPort.slice(0, -pm[0].length); }
    return { protocol: proto, host: host, port: port, path: path || '', query: query };
  };
  Url.prototype.getHost = function () { return this._parts().host; };
  Url.prototype.getPath = function () { return this._parts().path || '/'; };
  Url.prototype.getQueryString = function () { return this._parts().query; };
  Url.prototype.getPathWithQuery = function () { var p = this._parts(); return (p.path || '/') + (p.query ? '?' + p.query : ''); };
  Object.defineProperty(Url.prototype, 'protocol', { get: function () { return this._parts().protocol; } });
  Object.defineProperty(Url.prototype, 'port', { get: function () { return this._parts().port; } });
  Object.defineProperty(Url.prototype, 'host', { get: function () { return this._parts().host.split('.'); } });
  Object.defineProperty(Url.prototype, 'path', { get: function () { return this._parts().path.split('/').filter(function (x) { return x !== ''; }); } });

  function norm(d) {
    if (!Array.isArray(d.params)) d.params = [];
    if (!Array.isArray(d.headers)) d.headers = [];
    if (!d.body || typeof d.body !== 'object') d.body = { mode: 'none' };
    if (!Array.isArray(d.body.form)) d.body.form = [];
    return d;
  }

  function Request(d, readonly) {
    norm(d);
    this._d = d;
    this._url = new Url(d);
    this.headers = new PropList(function () { return d.headers; }, true, readonly);
    var body = d.body;
    this.body = {
      get mode() { return body.mode === 'json' ? 'raw' : body.mode; },
      get raw() { return body.raw === undefined ? '' : body.raw; },
      set raw(v) { if (readonly) return; body.raw = str(v); if (body.mode === 'none' || !body.mode) body.mode = 'raw'; },
      urlencoded: new PropList(function () { return body.form; }, false, readonly),
      formdata: new PropList(function () { return body.form; }, false, readonly),
      get graphql() { return body.graphql; },
      update: function (v) { if (readonly) return; if (typeof v === 'object' && v !== null && v.raw !== undefined) v = v.raw; body.raw = str(v); if (!body.mode || body.mode === 'none') body.mode = 'raw'; },
      isEmpty: function () { return !body.mode || body.mode === 'none' || ((body.mode === 'raw' || body.mode === 'json') && !body.raw); },
      toString: function () { return body.raw === undefined ? '' : String(body.raw); },
      toJSON: function () { return { mode: body.mode, raw: body.raw }; }
    };
  }
  Object.defineProperty(Request.prototype, 'url', {
    get: function () { return this._url; },
    set: function (v) { this._url.update(String(v)); }
  });
  Object.defineProperty(Request.prototype, 'method', {
    get: function () { return String(this._d.method || 'GET').toUpperCase(); },
    set: function (v) { this._d.method = String(v).toUpperCase(); }
  });
  Object.defineProperty(Request.prototype, 'name', { get: function () { return this._d.name || ''; } });
  Request.prototype.addHeader = function (h, v) { this.headers.add(h, v); };
  Request.prototype.upsertHeader = function (h, v) { this.headers.upsert(h, v); };
  Request.prototype.removeHeader = function (k) { this.headers.remove(k); };
  Request.prototype.addQueryParams = function (p) {
    var q = this._url.query;
    if (typeof p === 'string') splitQuery(p).forEach(function (x) { q.add(x); });
    else if (Array.isArray(p)) p.forEach(function (x) { q.add(x); });
    else if (p) q.add(p);
  };
  Request.prototype.removeQueryParams = function (names) {
    var q = this._url.query;
    (Array.isArray(names) ? names : [names]).forEach(function (n) { q.remove(n); });
  };
  Request.prototype.toJSON = function () {
    return { method: this.method, url: this._url.toString(), header: this.headers.all(), body: this.body.toJSON() };
  };

  // ---- assertions (a chai subset) ----

  function AssertionError(msg) { this.message = msg; this.name = 'AssertionError'; }
  AssertionError.prototype = Object.create(Error.prototype);
  AssertionError.prototype.constructor = AssertionError;
  AssertionError.prototype.toString = function () { return 'AssertionError: ' + this.message; };

  function A(obj, msg) {
    this._obj = obj; this._msg = msg; this._not = false; this._deep = false; this._any = false;
    this._contains = false; this._own = false; this._nested = false; this._len = false;
  }
  A.prototype._assert = function (ok, msg, neg) {
    if (this._not) ok = !ok;
    if (!ok) throw new AssertionError((this._msg ? this._msg + ': ' : '') + (this._not ? neg : msg));
    return this;
  };
  A.prototype._x = function () { return show(this._obj); };
  A.prototype._res = function (what) {
    if (!this._obj || !this._obj.__isResponse) throw new TypeError(what + ' works on pm.response (or a pm.sendRequest answer)');
    return this._obj;
  };
  A.prototype._val = function () { return this._len ? (this._obj == null ? undefined : this._obj.length) : this._obj; };

  ['to', 'be', 'been', 'is', 'that', 'which', 'and', 'has', 'have', 'with', 'at', 'of', 'same', 'but', 'does', 'still', 'also']
    .forEach(function (n) { Object.defineProperty(A.prototype, n, { get: function () { return this; } }); });
  Object.defineProperty(A.prototype, 'not', { get: function () { this._not = !this._not; return this; } });
  Object.defineProperty(A.prototype, 'deep', { get: function () { this._deep = true; return this; } });
  Object.defineProperty(A.prototype, 'any', { get: function () { this._any = true; return this; } });
  Object.defineProperty(A.prototype, 'all', { get: function () { this._any = false; return this; } });
  Object.defineProperty(A.prototype, 'own', { get: function () { this._own = true; return this; } });
  Object.defineProperty(A.prototype, 'nested', { get: function () { this._nested = true; return this; } });

  // chainable: callable, and also a flag for the words after it (include.keys, length.above)
  function chainable(names, flag, fn) {
    names.forEach(function (n) {
      Object.defineProperty(A.prototype, n, {
        get: function () {
          var self = this;
          self[flag] = true;
          var f = function () { return fn.apply(self, arguments); };
          Object.setPrototypeOf(f, self);
          return f;
        }
      });
    });
  }

  function flag(names, fn) {
    names.forEach(function (n) { Object.defineProperty(A.prototype, n, { get: function () { fn.call(this); return this; } }); });
  }
  function method(names, fn) { names.forEach(function (n) { A.prototype[n] = fn; }); }

  function includes(obj, v, deep) {
    if (typeof obj === 'string') return obj.indexOf(str(v)) >= 0;
    if (Array.isArray(obj)) return obj.some(function (x) { return deep || (typeof v === 'object' && v !== null) ? deepEq(x, v) : x === v; });
    if (obj && typeof obj === 'object') {
      if (v && typeof v === 'object') {
        return Object.keys(v).every(function (k) { return k in obj && (deep ? deepEq(obj[k], v[k]) : obj[k] === v[k] || deepEq(obj[k], v[k])); });
      }
      return Object.keys(obj).some(function (k) { return obj[k] === v; });
    }
    return false;
  }

  chainable(['include', 'contain', 'includes', 'contains'], '_contains', function (v) {
    return this._assert(includes(this._obj, v, this._deep), 'expected ' + this._x() + ' to include ' + show(v), 'expected ' + this._x() + ' to not include ' + show(v));
  });
  chainable(['length'], '_len', function (n) {
    this._len = false;
    var len = this._obj == null ? undefined : this._obj.length;
    return this._assert(len === n, 'expected ' + this._x() + ' to have a length of ' + n + ' but got ' + len, 'expected ' + this._x() + ' to not have a length of ' + n);
  });
  method(['lengthOf'], function (n) {
    var len = this._obj == null ? undefined : this._obj.length;
    return this._assert(len === n, 'expected ' + this._x() + ' to have a length of ' + n + ' but got ' + len, 'expected ' + this._x() + ' to not have a length of ' + n);
  });
  method(['equal', 'equals', 'eq'], function (v) {
    var ok = this._deep ? deepEq(this._obj, v) : this._obj === v;
    return this._assert(ok, 'expected ' + this._x() + ' to ' + (this._deep ? 'deeply ' : '') + 'equal ' + show(v), 'expected ' + this._x() + ' to not ' + (this._deep ? 'deeply ' : '') + 'equal ' + show(v));
  });
  method(['eql', 'eqls'], function (v) {
    return this._assert(deepEq(this._obj, v), 'expected ' + this._x() + ' to deeply equal ' + show(v), 'expected ' + this._x() + ' to not deeply equal ' + show(v));
  });
  function cmp(names, word, test) {
    method(names, function (n) {
      var v = this._val(), what = this._len ? 'length ' + v : this._x();
      return this._assert(test(v, n), 'expected ' + what + ' to be ' + word + ' ' + n, 'expected ' + what + ' to not be ' + word + ' ' + n);
    });
  }
  cmp(['above', 'gt', 'greaterThan'], 'above', function (a, b) { return a > b; });
  cmp(['below', 'lt', 'lessThan'], 'below', function (a, b) { return a < b; });
  cmp(['least', 'gte', 'greaterThanOrEqual'], 'at least', function (a, b) { return a >= b; });
  cmp(['most', 'lte', 'lessThanOrEqual'], 'at most', function (a, b) { return a <= b; });
  method(['within'], function (lo, hi) {
    var v = this._val();
    return this._assert(v >= lo && v <= hi, 'expected ' + show(v) + ' to be within ' + lo + '..' + hi, 'expected ' + show(v) + ' to not be within ' + lo + '..' + hi);
  });
  method(['closeTo', 'approximately'], function (v, d) {
    return this._assert(Math.abs(this._obj - v) <= d, 'expected ' + this._x() + ' to be close to ' + v + ' +/- ' + d, 'expected ' + this._x() + ' to not be close to ' + v + ' +/- ' + d);
  });
  method(['property'], function (name, val) {
    var obj = this._obj, found, value;
    if (this._nested) { var r = getPath(obj, name); found = r.found; value = r.value; }
    else if (obj !== null && obj !== undefined) {
      found = this._own ? Object.prototype.hasOwnProperty.call(obj, name) : (typeof obj === 'object' || typeof obj === 'function' ? name in obj : obj[name] !== undefined);
      value = found ? obj[name] : undefined;
    }
    if (arguments.length > 1) {
      var ok = found && (this._deep ? deepEq(value, val) : value === val);
      this._assert(ok, 'expected ' + this._x() + ' to have property ' + show(name) + ' of ' + show(val) + (found ? ', but got ' + show(value) : ''),
        'expected ' + this._x() + ' to not have property ' + show(name) + ' of ' + show(val));
    } else {
      this._assert(found, 'expected ' + this._x() + ' to have property ' + show(name), 'expected ' + this._x() + ' to not have property ' + show(name));
    }
    if (!this._not) this._obj = value;
    return this;
  });
  method(['ownProperty', 'haveOwnProperty'], function (name) {
    var ok = this._obj != null && Object.prototype.hasOwnProperty.call(this._obj, name);
    return this._assert(ok, 'expected ' + this._x() + ' to have own property ' + show(name), 'expected ' + this._x() + ' to not have own property ' + show(name));
  });
  method(['a', 'an'], function (type) {
    var t = typeOf(this._obj);
    type = String(type).toLowerCase();
    return this._assert(t === type, 'expected ' + this._x() + ' to be a' + (/^[aeiou]/.test(type) ? 'n ' : ' ') + type, 'expected ' + this._x() + ' not to be a' + (/^[aeiou]/.test(type) ? 'n ' : ' ') + type);
  });
  method(['instanceOf', 'instanceof'], function (c) {
    return this._assert(this._obj instanceof c, 'expected ' + this._x() + ' to be an instance of ' + (c && c.name), 'expected ' + this._x() + ' to not be an instance of ' + (c && c.name));
  });
  method(['match', 'matches'], function (re) {
    return this._assert(re.test(str(this._obj)), 'expected ' + this._x() + ' to match ' + re, 'expected ' + this._x() + ' not to match ' + re);
  });
  method(['string'], function (s) {
    return this._assert(str(this._obj).indexOf(s) >= 0, 'expected ' + this._x() + ' to contain ' + show(s), 'expected ' + this._x() + ' to not contain ' + show(s));
  });
  method(['oneOf'], function (list) {
    var o = this._obj;
    var ok = Array.isArray(list) && list.some(function (x) { return x === o || deepEq(x, o); });
    return this._assert(ok, 'expected ' + this._x() + ' to be one of ' + show(list), 'expected ' + this._x() + ' to not be one of ' + show(list));
  });
  method(['members'], function (list) {
    var o = Array.isArray(this._obj) ? this._obj : [];
    var all = list.every(function (x) { return o.some(function (y) { return deepEq(x, y); }); });
    var ok = this._contains ? all : all && o.length === list.length && o.every(function (y) { return list.some(function (x) { return deepEq(x, y); }); });
    return this._assert(ok, 'expected ' + this._x() + ' to have the same members as ' + show(list), 'expected ' + this._x() + ' to not have the same members as ' + show(list));
  });
  method(['keys', 'key'], function () {
    var want = [];
    for (var i = 0; i < arguments.length; i++) want = want.concat(Array.isArray(arguments[i]) ? arguments[i] : (typeof arguments[i] === 'object' && arguments[i] ? Object.keys(arguments[i]) : [arguments[i]]));
    var have = this._obj && typeof this._obj === 'object' ? Object.keys(this._obj) : [];
    var ok;
    if (this._any) ok = want.some(function (k) { return have.indexOf(String(k)) >= 0; });
    else {
      ok = want.every(function (k) { return have.indexOf(String(k)) >= 0; });
      if (!this._contains) ok = ok && have.length === want.length;
    }
    return this._assert(ok, 'expected ' + this._x() + ' to have ' + (this._any ? 'any of ' : '') + 'keys ' + want.map(show).join(', '),
      'expected ' + this._x() + ' to not have ' + (this._any ? 'any of ' : '') + 'keys ' + want.map(show).join(', '));
  });
  method(['satisfy', 'satisfies'], function (fn) {
    return this._assert(!!fn(this._obj), 'expected ' + this._x() + ' to satisfy the function', 'expected ' + this._x() + ' to not satisfy the function');
  });
  method(['throw', 'throws', 'Throw'], function (what) {
    var threw = false, err;
    try { this._obj(); } catch (e) { threw = true; err = e; }
    var ok = threw;
    if (threw && what !== undefined) {
      var m = err && err.message !== undefined ? String(err.message) : String(err);
      if (what instanceof RegExp) ok = what.test(m);
      else if (typeof what === 'string') ok = m.indexOf(what) >= 0;
      else if (typeof what === 'function') ok = err instanceof what;
    }
    return this._assert(ok, 'expected the function to throw' + (what !== undefined ? ' ' + show(what) : ''), 'expected the function to not throw' + (threw ? ' but it threw ' + show(err && err.message) : ''));
  });
  flag(['ok'], function () {
    if (this._obj && this._obj.__isResponse) {
      this._assert(this._obj.code === 200, 'expected response to have status code 200 but got ' + this._obj.code, 'expected response to not have status code 200');
    } else this._assert(!!this._obj, 'expected ' + this._x() + ' to be truthy', 'expected ' + this._x() + ' to be falsy');
  });
  flag(['true'], function () { this._assert(this._obj === true, 'expected ' + this._x() + ' to be true', 'expected ' + this._x() + ' to be false'); });
  flag(['false'], function () { this._assert(this._obj === false, 'expected ' + this._x() + ' to be false', 'expected ' + this._x() + ' to be true'); });
  flag(['null'], function () { this._assert(this._obj === null, 'expected ' + this._x() + ' to be null', 'expected ' + this._x() + ' not to be null'); });
  flag(['undefined'], function () { this._assert(this._obj === undefined, 'expected ' + this._x() + ' to be undefined', 'expected ' + this._x() + ' not to be undefined'); });
  flag(['NaN'], function () { this._assert(typeof this._obj === 'number' && isNaN(this._obj), 'expected ' + this._x() + ' to be NaN', 'expected ' + this._x() + ' not to be NaN'); });
  flag(['exist', 'exists'], function () { this._assert(this._obj !== null && this._obj !== undefined, 'expected ' + this._x() + ' to exist', 'expected ' + this._x() + ' to not exist'); });
  flag(['empty'], function () {
    var o = this._obj, e;
    if (typeof o === 'string' || Array.isArray(o)) e = o.length === 0;
    else if (o && typeof o === 'object') e = Object.keys(o).length === 0;
    else e = !o;
    this._assert(e, 'expected ' + this._x() + ' to be empty', 'expected ' + this._x() + ' not to be empty');
  });
  // responses
  function statusFlag(names, word, test) {
    flag(names, function () {
      var r = this._res('.' + names[0]);
      this._assert(test(r.code), 'expected response code to be ' + word + ' but found ' + r.code, 'expected response code to not be ' + word + ' but found ' + r.code);
    });
  }
  statusFlag(['success'], '2XX', function (c) { return c >= 200 && c < 300; });
  statusFlag(['info'], '1XX', function (c) { return c >= 100 && c < 200; });
  statusFlag(['redirection'], '3XX', function (c) { return c >= 300 && c < 400; });
  statusFlag(['clientError'], '4XX', function (c) { return c >= 400 && c < 500; });
  statusFlag(['serverError'], '5XX', function (c) { return c >= 500; });
  statusFlag(['error'], '4XX or 5XX', function (c) { return c >= 400; });
  statusFlag(['accepted'], '202', function (c) { return c === 202; });
  statusFlag(['badRequest'], '400', function (c) { return c === 400; });
  statusFlag(['unauthorized', 'unauthorised'], '401', function (c) { return c === 401; });
  statusFlag(['forbidden'], '403', function (c) { return c === 403; });
  statusFlag(['notFound'], '404', function (c) { return c === 404; });
  statusFlag(['rateLimited'], '429', function (c) { return c === 429; });
  flag(['json'], function () {
    var r = this._res('.json'), ok = true;
    try { JSON.parse(r.text()); } catch (e) { ok = false; }
    this._assert(ok, 'expected response body to be a valid json', 'expected response body to not be a valid json');
  });
  flag(['withBody'], function () {
    var r = this._res('.withBody');
    this._assert(r.text().length > 0, 'expected response to have content in body', 'expected response to not have content in body');
  });
  method(['status'], function (c) {
    var r = this._res('.status()');
    if (typeof c === 'string') {
      return this._assert(r.status === c, "expected response to have status reason '" + c + "' but got '" + r.status + "'", "expected response to not have status reason '" + c + "'");
    }
    return this._assert(r.code === c, 'expected response to have status code ' + c + ' but got ' + r.code, 'expected response to not have status code ' + c);
  });
  method(['header'], function (k, v) {
    var r = this._res('.header()');
    var got = r.headers.get(k);
    if (arguments.length < 2) {
      return this._assert(got !== undefined, "expected response to have header with key '" + k + "'", "expected response to not have header with key '" + k + "'");
    }
    return this._assert(got !== undefined && String(got) === String(v), "expected '" + k + "' response header to be '" + v + "' but got '" + got + "'",
      "expected '" + k + "' response header to not be '" + v + "'");
  });
  method(['body'], function (v) {
    var r = this._res('.body()');
    if (arguments.length === 0) return this._assert(r.text().length > 0, 'expected response to have content in body', 'expected response to not have content in body');
    if (v instanceof RegExp) return this._assert(v.test(r.text()), 'expected response body to match ' + v, 'expected response body to not match ' + v);
    if (typeof v === 'object') {
      var j; try { j = JSON.parse(r.text()); } catch (e) { j = undefined; }
      return this._assert(deepEq(j, v), 'expected response body json to equal ' + show(v) + ' but got ' + show(j), 'expected response body json to not equal ' + show(v));
    }
    return this._assert(r.text() === str(v), 'expected response body to equal ' + show(v) + ' but got ' + show(r.text()), 'expected response body to not equal ' + show(v));
  });
  method(['jsonBody'], function (path, val) {
    var r = this._res('.jsonBody()'), j, ok = true;
    try { j = JSON.parse(r.text()); } catch (e) { ok = false; }
    if (arguments.length === 0) return this._assert(ok, 'expected response body to be a valid json', 'expected response body to not be a valid json');
    if (typeof path === 'object' && path !== null) {
      return this._assert(ok && deepEq(j, path), 'expected response body json to equal ' + show(path) + ' but got ' + show(j), 'expected response body json to not equal ' + show(path));
    }
    var g = ok ? getPath(j, path) : { found: false };
    if (arguments.length < 2) return this._assert(g.found, "expected response body json to have path '" + path + "'", "expected response body json to not have path '" + path + "'");
    return this._assert(g.found && deepEq(g.value, val), "expected response body json at '" + path + "' to equal " + show(val) + ' but got ' + show(g.value),
      "expected response body json at '" + path + "' to not equal " + show(val));
  });

  function expect(v, msg) { return new A(v, msg); }
  expect.fail = function (a, b, msg) { throw new AssertionError(typeof a === 'string' && b === undefined ? a : (msg || 'expect.fail()')); };

  // ---- response ----

  function Response(meta, body) {
    var rows = (meta.headers || []).map(function (kv) { return { key: kv[0], value: kv[1], on: true }; });
    this.code = meta.code;
    this.status = meta.status;
    this.responseTime = meta.responseTime;
    this.responseSize = meta.responseSize;
    this.headers = new PropList(function () { return rows; }, true, true);
    this._body = body === undefined ? '' : String(body);
    Object.defineProperty(this, '__isResponse', { value: true });
  }
  Response.prototype.text = function () { return this._body; };
  Response.prototype.json = function () {
    try { return JSON.parse(this._body); } catch (e) {
      var err = new Error('the response body is not JSON (' + e.message + ')');
      err.name = 'JSONError';
      throw err;
    }
  };
  Response.prototype.reason = function () { return this.status; };
  Response.prototype.toJSON = function () { return { code: this.code, status: this.status, headers: this.headers.all(), responseTime: this.responseTime, responseSize: this.responseSize }; };
  Object.defineProperty(Response.prototype, 'to', { get: function () { return new A(this); } });

  // ---- pm ----

  var pm = {
    test: function (name, fn) {
      name = str(name);
      if (typeof fn !== 'function') { tests.push({ name: name, ok: false, error: 'pm.test needs a function' }); return; }
      try {
        if (fn.length > 0) fn(function (err) { if (err) throw err; });
        else fn();
        tests.push({ name: name, ok: true, error: '' });
      } catch (e) {
        var msg = e && e.message !== undefined ? String(e.message) : String(e);
        if (e && e.name && e.name !== 'AssertionError' && e.name !== 'Error') msg = e.name + ': ' + msg;
        tests.push({ name: name, ok: false, error: msg });
      }
    },
    expect: expect,
    info: {},
    execution: {
      setNextRequest: function (n) { next.set = true; next.value = n === null || n === undefined ? null : String(n); }
    },
    sendRequest: function (req, cb) {
      var spec = typeof req === 'string' ? { url: req } : (req || {});
      var out = JSON.parse(go.send(JSON.stringify(spec, function (k, v) { return v instanceof Url ? v.toString() : v; })));
      var err = null, res;
      if (out.error) { err = new Error(out.error); } else { res = new Response(out, out.body); }
      if (typeof cb === 'function') { cb(err, res); return; }
      return err ? Promise.reject(err) : Promise.resolve(res);
    },
    visualizer: { set: function () {}, clear: function () {} },
    require: function (n) { return G.require(n); }
  };
  pm.test.skip = function () {};
  G.pm = pm;
  G.postman = {
    setNextRequest: pm.execution.setNextRequest,
    setEnvironmentVariable: function (k, v) { S.environment.set(k, v); },
    getEnvironmentVariable: function (k) { return S.environment.get(k); },
    clearEnvironmentVariable: function (k) { S.environment.unset(k); },
    clearEnvironmentVariables: function () { S.environment.clear(); },
    setGlobalVariable: function (k, v) { S.globals.set(k, v); },
    getGlobalVariable: function (k) { return S.globals.get(k); },
    clearGlobalVariable: function (k) { S.globals.unset(k); },
    clearGlobalVariables: function () { S.globals.clear(); },
    getResponseHeader: function (k) { return pm.response ? pm.response.headers.get(k) : undefined; }
  };

  function fmtArg(a) {
    if (typeof a === 'string') return a;
    if (a === undefined) return 'undefined';
    if (typeof a === 'function') return '[Function]';
    if (a instanceof Error) return (a.name || 'Error') + ': ' + a.message;
    try { var s = JSON.stringify(a); return s === undefined ? String(a) : s; } catch (e) { return String(a); }
  }
  function logger(level) { return function () { go.log(level, Array.prototype.map.call(arguments, fmtArg).join(' ')); }; }
  G.console = { log: logger('log'), info: logger('info'), warn: logger('warn'), error: logger('error'), debug: logger('debug') };

  G.setTimeout = function (fn) {
    var args = Array.prototype.slice.call(arguments, 2);
    timers.push(typeof fn === 'function' ? function () { fn.apply(null, args); } : null);
    return timers.length;
  };
  G.setInterval = G.setTimeout;
  G.setImmediate = G.setTimeout;
  G.clearTimeout = function (id) { if (id > 0 && id <= timers.length) timers[id - 1] = null; };
  G.clearInterval = G.clearTimeout;
  G.atob = function (s) { return go.atob(str(s)); };
  G.btoa = function (s) { return go.btoa(str(s)); };

  // ---- crypto ----

  function WordArray(hex) { this._hex = hex; this.sigBytes = hex.length / 2; }
  WordArray.prototype.toString = function (enc) { return (enc || Hex).stringify(this); };
  WordArray.prototype.concat = function (o) { this._hex += o._hex; this.sigBytes = this._hex.length / 2; return this; };
  var Hex = { stringify: function (w) { return w._hex; }, parse: function (h) { return new WordArray(String(h).toLowerCase()); } };
  var B64 = { stringify: function (w) { return go.hexToB64(w._hex); }, parse: function (s) { return new WordArray(go.b64ToHex(String(s))); } };
  var Utf8 = { stringify: function (w) { return go.hexToUtf8(w._hex); }, parse: function (s) { return new WordArray(go.utf8ToHex(String(s))); } };
  var Latin1 = { stringify: function (w) { return go.hexToLatin1(w._hex); }, parse: function (s) { return new WordArray(go.latin1ToHex(String(s))); } };
  function wa(x) { return x instanceof WordArray ? x : Utf8.parse(x === undefined || x === null ? '' : String(x)); }
  function hasher(alg) { return function (m) { return new WordArray(go.hash(alg, wa(m)._hex)); }; }
  function hmacer(alg) { return function (m, k) { return new WordArray(go.hmac(alg, wa(k)._hex, wa(m)._hex)); }; }
  var CryptoJS = {
    enc: { Hex: Hex, Base64: B64, Utf8: Utf8, Latin1: Latin1 },
    lib: { WordArray: { create: function () { return new WordArray(''); } } },
    MD5: hasher('md5'), SHA1: hasher('sha1'), SHA256: hasher('sha256'), SHA512: hasher('sha512'),
    HmacMD5: hmacer('md5'), HmacSHA1: hmacer('sha1'), HmacSHA256: hmacer('sha256'), HmacSHA512: hmacer('sha512')
  };
  G.CryptoJS = CryptoJS;
  G.crypto = {
    md5: function (s) { return hasher('md5')(s).toString(); },
    sha1: function (s) { return hasher('sha1')(s).toString(); },
    sha256: function (s) { return hasher('sha256')(s).toString(); },
    sha512: function (s) { return hasher('sha512')(s).toString(); },
    hmacSha256: function (message, key) { return hmacer('sha256')(message, key).toString(); },
    hmacSha1: function (message, key) { return hmacer('sha1')(message, key).toString(); },
    base64: function (s) { return wa(s).toString(B64); },
    base64decode: function (s) { return B64.parse(s).toString(Utf8); },
    randomUUID: function () { return go.uuid(); }
  };
  G.require = function (name) {
    switch (name) {
      case 'crypto-js': return CryptoJS;
      case 'uuid': return { v4: function () { return go.uuid(); } };
      case 'chai': return { expect: expect, AssertionError: AssertionError };
    }
    throw new Error("require('" + name + "'): only crypto-js, uuid and chai are here");
  };

  // ---- called by the engine ----

  G.__init = function (json) {
    input = JSON.parse(json);
    var v = input.vars || {};
    S.runtime = new VarScope('runtime', v.runtime, false);
    S.data = new VarScope('data', v.data, false);
    S.environment = new VarScope('environment', v.environment, true);
    S.collection = new VarScope('collection', v.collection, true);
    S.globals = new VarScope('globals', v.globals, true);
    pm.environment = S.environment;
    pm.environment.name = input.env_name || '';
    pm.collectionVariables = S.collection;
    pm.globals = S.globals;
    pm.iterationData = S.data;
    pm.variables = {
      get: lookupAll,
      has: function (k) { return lookupAll(k) !== undefined; },
      set: function (k, val) { S.runtime.set(k, val); },
      unset: function (k) { S.runtime.unset(k); },
      clear: function () { S.runtime.clear(); },
      toObject: function () {
        var o = {};
        [S.globals, S.collection, S.environment, S.data, S.runtime].forEach(function (s) { var x = s.toObject(); for (var k in x) o[k] = x[k]; });
        return o;
      },
      replaceIn: function (s) { return replaceVars(s, lookupAll); }
    };
    var info = input.info || {};
    pm.info = { eventName: '', iteration: info.iteration || 0, iterationCount: info.iterationCount || 1, requestName: info.requestName || '', requestId: info.requestId || '' };
    reqData = norm(input.request || {});
    pm.request = new Request(reqData, false);
    G.environment = S.environment.toObject();
    G.globals = S.globals.toObject();
    G.data = S.data.toObject();
    G.iteration = pm.info.iteration;
  };

  G.__begin = function (event) {
    pm.info.eventName = event;
    G.tests = {};
  };

  G.__end = function () {
    for (var i = 0; i < timers.length && i < 1000; i++) {
      var t = timers[i];
      timers[i] = null;
      if (t) t();
    }
    timers = [];
    var t2 = G.tests;
    if (t2 && typeof t2 === 'object') {
      Object.keys(t2).forEach(function (k) { tests.push({ name: k, ok: !!t2[k], error: t2[k] ? '' : 'the test was false' }); });
    }
    G.tests = {};
  };

  G.__setSent = function (json) {
    var s = JSON.parse(json);
    var d = { name: reqData.name, method: s.method, url: s.url, params: [], headers: (s.headers || []).map(function (kv) { return { key: kv[0], value: kv[1], on: true }; }),
      body: { mode: s.body === undefined || s.body === null ? 'none' : 'raw', raw: s.body } };
    pm.request = new Request(d, true);
  };

  G.__setResponse = function (json, body) {
    var r = new Response(JSON.parse(json), body);
    pm.response = r;
    G.responseBody = r.text();
    G.responseCode = { code: r.code, name: r.status, detail: r.status };
    G.responseTime = r.responseTime;
    var h = {};
    r.headers.all().forEach(function (kv) { h[kv.key] = kv.value; });
    G.responseHeaders = h;
  };

  G.__state = function () {
    var runtime = {};
    S.runtime._keys.forEach(function (k) { runtime[k] = S.runtime._vals[k]; });
    return JSON.stringify({
      request: reqData,
      runtime: runtime,
      environment: S.environment._list(),
      collection: S.collection._list(),
      globals: S.globals._list(),
      changes: { order: changeOrder, environment: changes.environment, collection: changes.collection, globals: changes.globals },
      tests: tests,
      next: next
    }, function (k, v) { return typeof v === 'function' ? undefined : v; });
  };
})(this);
