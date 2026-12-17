package com.autolua.autolua2.mln.ud;

import android.util.Log;
import com.immomo.mls.util.JsonUtil;
import java.lang.reflect.Method;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaBoolean;
import org.luaj.vm2.LuaNumber;
import org.luaj.vm2.LuaString;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.utils.LuaApiUsed;

/**
 * Plain-table JSON bridge for MLN Lite VMs supporting both dot-call (`json.encode(t)`)
 * and colon-call (`json:encode(t)`), matching the C++ worker's global `json` API.
 * (MLN's `registerSC` enforces colon-only calls in libluajapi, so we bind directly onto a LuaTable.)
 */
@LuaApiUsed
public class LuaJson {
  private static final String TAG = "LuaJson";
  public static final String LUA_CLASS_NAME = "json";
  private static final Method ENCODE_METHOD;
  private static final Method DECODE_METHOD;

  static {
    Method enc = null;
    Method dec = null;
    try {
      enc = LuaJson.class.getMethod("luaEncode", long.class, LuaValue[].class);
      dec = LuaJson.class.getMethod("luaDecode", long.class, LuaValue[].class);
    } catch (Throwable t) {
      Log.e(TAG, "Failed to locate LuaJson bridge methods", t);
    }
    ENCODE_METHOD = enc;
    DECODE_METHOD = dec;
  }

  public static void install(Globals globals) {
    if (globals == null || ENCODE_METHOD == null || DECODE_METHOD == null) {
      return;
    }
    try {
      LuaTable tbl = LuaTable.create(globals);
      tbl.set("encode", LuaJson.class, ENCODE_METHOD);
      tbl.set("decode", LuaJson.class, DECODE_METHOD);
      globals.set(LUA_CLASS_NAME, tbl);
    } catch (Throwable t) {
      Log.e(TAG, "Failed to install global json table into MLN Globals", t);
    }
  }

  private static Object luaToJsonObject(LuaValue v, int depth) throws Exception {
    if (depth > 64) {
      throw new IllegalArgumentException("json.encode: maximum nesting depth exceeded");
    }
    if (v == null || v.isNil()) {
      return JSONObject.NULL;
    }
    switch (v.type()) {
      case LuaValue.LUA_TBOOLEAN:
        return v.toBoolean();
      case LuaValue.LUA_TNUMBER: {
        double d = v.toDouble();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
          throw new IllegalArgumentException("json.encode: cannot encode NaN or Infinity");
        }
        if (d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
          return (long) d;
        }
        return d;
      }
      case LuaValue.LUA_TSTRING:
        return v.toJavaString();
      case LuaValue.LUA_TTABLE: {
        LuaTable t = v.toLuaTable();
        int count = 0;
        int maxIdx = 0;
        boolean isArray = true;
        for (Object item : t) {
          LuaTable.KV kv = (LuaTable.KV) item;
          if (kv.key.type() != LuaValue.LUA_TNUMBER) {
            isArray = false;
            break;
          }
          double kd = kv.key.toDouble();
          int ki = (int) kd;
          if (kd != ki || ki < 1) {
            isArray = false;
            break;
          }
          if (ki > maxIdx) maxIdx = ki;
          count++;
        }
        if (isArray && count > 0 && count == maxIdx) {
          JSONArray arr = new JSONArray();
          for (int i = 1; i <= maxIdx; i++) {
            arr.put(luaToJsonObject(t.get(i), depth + 1));
          }
          return arr;
        }
        JSONObject obj = new JSONObject();
        for (Object item : t) {
          LuaTable.KV kv = (LuaTable.KV) item;
          String key;
          if (kv.key.type() == LuaValue.LUA_TSTRING) {
            key = kv.key.toJavaString();
          } else if (kv.key.type() == LuaValue.LUA_TNUMBER) {
            double kd = kv.key.toDouble();
            key = (kd == Math.rint(kd)) ? Long.toString((long) kd) : Double.toString(kd);
          } else {
            continue;
          }
          obj.put(key, luaToJsonObject(kv.value, depth + 1));
        }
        return obj;
      }
      default:
        throw new IllegalArgumentException("json.encode: unsupported type " + v.type());
    }
  }

  private static int firstArgOffset(Globals globals, LuaValue[] p) {
    if (globals == null || p == null || p.length == 0 || !p[0].isTable()) {
      return 0;
    }
    LuaValue self = globals.get(LUA_CLASS_NAME);
    return (self != null && self.isTable() && p[0].equals(self)) ? 1 : 0;
  }

  @LuaApiUsed
  public static LuaValue[] luaEncode(long L, LuaValue[] p) {
    Globals globals = Globals.getGlobalsByLState(L);
    int off = firstArgOffset(globals, p);
    LuaValue value = (p != null && p.length > off) ? p[off] : LuaValue.Nil();
    LuaValue prettyVal = (p != null && p.length > off + 1) ? p[off + 1] : null;
    return encode(value, prettyVal);
  }

  @LuaApiUsed
  public static LuaValue[] luaDecode(long L, LuaValue[] p) {
    Globals globals = Globals.getGlobalsByLState(L);
    int off = firstArgOffset(globals, p);
    String text = (p != null && p.length > off && p[off].isString()) ? p[off].toJavaString() : null;
    return decode(globals, text);
  }

  public static LuaValue[] encode(LuaValue value, LuaValue prettyVal) {
    try {
      boolean pretty = prettyVal != null && prettyVal.isBoolean() && prettyVal.toBoolean();
      Object converted = luaToJsonObject(value, 0);
      String text;
      if (converted instanceof JSONObject) {
        text = pretty ? ((JSONObject) converted).toString(2) : converted.toString();
      } else if (converted instanceof JSONArray) {
        text = pretty ? ((JSONArray) converted).toString(2) : converted.toString();
      } else if (converted == JSONObject.NULL) {
        text = "null";
      } else if (converted instanceof String) {
        text = JSONObject.quote((String) converted);
      } else {
        text = String.valueOf(converted);
      }
      return new LuaValue[] { LuaString.valueOf(text) };
    } catch (Throwable t) {
      return new LuaValue[] { LuaValue.Nil(), LuaString.valueOf(t.getMessage() != null ? t.getMessage() : "json encode error") };
    }
  }

  public static LuaValue[] decode(Globals globals, String text) {
    if (text == null || text.trim().isEmpty()) {
      return new LuaValue[] { LuaValue.Nil(), LuaString.valueOf("json.decode: empty input") };
    }
    try {
      Object parsed = new JSONTokener(text).nextValue();
      if (parsed instanceof JSONObject) {
        return new LuaValue[] { JsonUtil.toLuaTable(globals, (JSONObject) parsed) };
      } else if (parsed instanceof JSONArray) {
        return new LuaValue[] { JsonUtil.toLuaTable(globals, (JSONArray) parsed) };
      } else if (parsed == null || parsed == JSONObject.NULL) {
        return new LuaValue[] { LuaValue.Nil() };
      } else if (parsed instanceof Boolean) {
        return new LuaValue[] { LuaBoolean.valueOf((Boolean) parsed) };
      } else if (parsed instanceof Number) {
        return new LuaValue[] { LuaNumber.valueOf(((Number) parsed).doubleValue()) };
      } else {
        return new LuaValue[] { LuaString.valueOf(String.valueOf(parsed)) };
      }
    } catch (Throwable t) {
      return new LuaValue[] { LuaValue.Nil(), LuaString.valueOf(t.getMessage() != null ? t.getMessage() : "json decode error") };
    }
  }
}
