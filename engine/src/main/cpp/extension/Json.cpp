#include "Json.h"

#include <cmath>
#include <cstdint>
#include <limits>
#include <string>

#include <cJSON.h>
#include <lua.hpp>

namespace {

constexpr int kMaxJsonDepth = 64;
int gNullSentinel = 0;

bool isArrayTable(lua_State* L, int absIndex, lua_Integer& outMax) {
    lua_Integer count = 0;
    lua_Integer maxIdx = 0;
    lua_pushnil(L);
    while (lua_next(L, absIndex) != 0) {
        lua_pop(L, 1); // pop value
        if (lua_type(L, -1) != LUA_TNUMBER || !lua_isinteger(L, -1)) {
            lua_pop(L, 1);
            return false;
        }
        lua_Integer k = lua_tointeger(L, -1);
        if (k < 1) {
            lua_pop(L, 1);
            return false;
        }
        if (k > maxIdx) maxIdx = k;
        ++count;
    }
    if (count == 0) {
        outMax = 0;
        return false; // empty table encodes as "{}"
    }
    if (count != maxIdx) {
        return false;
    }
    outMax = maxIdx;
    return true;
}

cJSON* encodeValue(lua_State* L, int index, int depth, std::string& err) {
    if (depth > kMaxJsonDepth) {
        err = "json.encode: maximum nesting depth exceeded";
        return nullptr;
    }
    int absIndex = lua_absindex(L, index);
    switch (lua_type(L, absIndex)) {
        case LUA_TNIL:
            return cJSON_CreateNull();
        case LUA_TBOOLEAN:
            return cJSON_CreateBool(lua_toboolean(L, absIndex) != 0);
        case LUA_TNUMBER: {
            double v = lua_tonumber(L, absIndex);
            if (!std::isfinite(v)) {
                err = "json.encode: cannot encode NaN or Infinity";
                return nullptr;
            }
            return cJSON_CreateNumber(v);
        }
        case LUA_TSTRING: {
            size_t len = 0;
            const char* s = lua_tolstring(L, absIndex, &len);
            if (!s) return cJSON_CreateString("");
            // cJSON strings are NUL-terminated; ensure valid copy.
            std::string copy(s, len);
            return cJSON_CreateString(copy.c_str());
        }
        case LUA_TLIGHTUSERDATA:
            if (lua_touserdata(L, absIndex) == &gNullSentinel) {
                return cJSON_CreateNull();
            }
            err = "json.encode: unsupported userdata value";
            return nullptr;
        case LUA_TTABLE: {
            lua_Integer arrayLen = 0;
            if (isArrayTable(L, absIndex, arrayLen)) {
                cJSON* arr = cJSON_CreateArray();
                if (!arr) {
                    err = "json.encode: out of memory";
                    return nullptr;
                }
                for (lua_Integer i = 1; i <= arrayLen; ++i) {
                    lua_rawgeti(L, absIndex, i);
                    cJSON* item = encodeValue(L, -1, depth + 1, err);
                    lua_pop(L, 1);
                    if (!item) {
                        cJSON_Delete(arr);
                        return nullptr;
                    }
                    cJSON_AddItemToArray(arr, item);
                }
                return arr;
            }
            cJSON* obj = cJSON_CreateObject();
            if (!obj) {
                err = "json.encode: out of memory";
                return nullptr;
            }
            lua_pushnil(L);
            while (lua_next(L, absIndex) != 0) {
                std::string key;
                int kt = lua_type(L, -2);
                if (kt == LUA_TSTRING) {
                    size_t klen = 0;
                    const char* ks = lua_tolstring(L, -2, &klen);
                    key.assign(ks ? ks : "", klen);
                } else if (kt == LUA_TNUMBER) {
                    if (lua_isinteger(L, -2)) {
                        key = std::to_string(lua_tointeger(L, -2));
                    } else {
                        key = std::to_string(lua_tonumber(L, -2));
                    }
                } else {
                    lua_pop(L, 2);
                    cJSON_Delete(obj);
                    err = std::string("json.encode: unsupported table key type: ") + lua_typename(L, kt);
                    return nullptr;
                }
                cJSON* val = encodeValue(L, -1, depth + 1, err);
                lua_pop(L, 1); // pop value, keep key
                if (!val) {
                    lua_pop(L, 1);
                    cJSON_Delete(obj);
                    return nullptr;
                }
                cJSON_AddItemToObject(obj, key.c_str(), val);
            }
            return obj;
        }
        default:
            err = std::string("json.encode: unsupported value type: ") + luaL_typename(L, absIndex);
            return nullptr;
    }
}

bool decodeNode(lua_State* L, const cJSON* node, int depth, std::string& err) {
    if (depth > kMaxJsonDepth) {
        err = "json.decode: maximum nesting depth exceeded";
        return false;
    }
    if (!lua_checkstack(L, 4)) {
        err = "json.decode: Lua stack overflow";
        return false;
    }
    if (!node) {
        lua_pushnil(L);
        return true;
    }
    switch (node->type & 0xFF) {
        case cJSON_False:
            lua_pushboolean(L, 0);
            return true;
        case cJSON_True:
            lua_pushboolean(L, 1);
            return true;
        case cJSON_NULL:
            lua_pushnil(L);
            return true;
        case cJSON_Number: {
            double d = node->valuedouble;
            double intPart = 0.0;
            if (std::isfinite(d) && std::modf(d, &intPart) == 0.0 &&
                d >= static_cast<double>(std::numeric_limits<int64_t>::min()) &&
                d < 9223372036854775808.0) {
                lua_pushinteger(L, static_cast<lua_Integer>(d));
            } else {
                lua_pushnumber(L, d);
            }
            return true;
        }
        case cJSON_String:
            lua_pushstring(L, node->valuestring ? node->valuestring : "");
            return true;
        case cJSON_Array: {
            int size = cJSON_GetArraySize(node);
            lua_createtable(L, size, 0);
            lua_Integer idx = 1;
            const cJSON* child = nullptr;
            cJSON_ArrayForEach(child, node) {
                if (!decodeNode(L, child, depth + 1, err)) {
                    lua_pop(L, 1);
                    return false;
                }
                lua_rawseti(L, -2, idx++);
            }
            return true;
        }
        case cJSON_Object: {
            int size = cJSON_GetArraySize(node);
            lua_createtable(L, 0, size);
            const cJSON* child = nullptr;
            cJSON_ArrayForEach(child, node) {
                lua_pushstring(L, child->string ? child->string : "");
                if (!decodeNode(L, child, depth + 1, err)) {
                    lua_pop(L, 2);
                    return false;
                }
                lua_rawset(L, -3);
            }
            return true;
        }
        default:
            lua_pushnil(L);
            return true;
    }
}

int lJsonEncode(lua_State* L) {
    luaL_checkany(L, 1);
    bool pretty = lua_gettop(L) >= 2 && lua_toboolean(L, 2) != 0;
    std::string err;
    cJSON* root = encodeValue(L, 1, 0, err);
    if (!root) {
        lua_pushnil(L);
        lua_pushlstring(L, err.data(), err.size());
        return 2;
    }
    char* text = pretty ? cJSON_Print(root) : cJSON_PrintUnformatted(root);
    cJSON_Delete(root);
    if (!text) {
        lua_pushnil(L);
        lua_pushliteral(L, "json.encode: failed to serialize");
        return 2;
    }
    lua_pushstring(L, text);
    cJSON_free(text);
    return 1;
}

int lJsonDecode(lua_State* L) {
    size_t len = 0;
    const char* raw = luaL_checklstring(L, 1, &len);
    const char* parseEnd = nullptr;
    // Lua guarantees raw[len] == '\0'; pass len + 1 when require_null_terminated is true.
    cJSON* root = cJSON_ParseWithLengthOpts(raw, len + 1, &parseEnd, 1);
    if (!root) {
        std::string err = "json.decode: invalid JSON";
        if (parseEnd && parseEnd >= raw && parseEnd <= raw + len + 1) {
            err += " at offset " + std::to_string(parseEnd - raw);
        }
        lua_pushnil(L);
        lua_pushlstring(L, err.data(), err.size());
        return 2;
    }
    std::string err;
    bool ok = decodeNode(L, root, 0, err);
    cJSON_Delete(root);
    if (!ok) {
        lua_pushnil(L);
        lua_pushlstring(L, err.data(), err.size());
        return 2;
    }
    return 1;
}

} // namespace

void injectJsonToLua(lua_State* L) {
    lua_createtable(L, 0, 3);
    luaL_Reg methods[] = {
        {"encode", lJsonEncode},
        {"decode", lJsonDecode},
        {nullptr, nullptr}
    };
    luaL_setfuncs(L, methods, 0);
    lua_pushlightuserdata(L, &gNullSentinel);
    lua_setfield(L, -2, "null");
    lua_setglobal(L, "json");
}
