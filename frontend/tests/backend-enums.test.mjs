import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import ts from "typescript";

const typesFile = fileURLToPath(new URL("../app/lib/types.ts", import.meta.url));
const javaRoot = fileURLToPath(new URL("../../src/main/java/com/arthur/labops/", import.meta.url));

/** Constants of a Java enum, read from its source with comments stripped (doc comments mention other constants). */
function javaEnumConstants(relativePath, name) {
  const source = readFileSync(join(javaRoot, relativePath), "utf8")
    .replace(/\/\*[\s\S]*?\*\//g, "")
    .replace(/\/\/.*$/gm, "");
  const body = source.match(new RegExp(`enum ${name}\\s*\\{([\\s\\S]*?)\\}`))[1].split(";")[0];
  return body.split(",").map((part) => part.trim().match(/^[A-Z][A-Z0-9_]*/)?.[0]).filter(Boolean);
}

/** String members of an exported union type alias in app/lib/types.ts. */
function tsUnionMembers(name) {
  const file = ts.createSourceFile(typesFile, readFileSync(typesFile, "utf8"), ts.ScriptTarget.ES2022, true);
  const alias = file.statements.find((node) => ts.isTypeAliasDeclaration(node) && node.name.text === name);
  assert.ok(alias, `type ${name} not found in app/lib/types.ts`);
  const members = ts.isUnionTypeNode(alias.type) ? alias.type.types : [alias.type];
  return members.map((member) => {
    assert.ok(ts.isLiteralTypeNode(member) && ts.isStringLiteral(member.literal), `${name} must be a union of string literals`);
    return member.literal.text;
  });
}

// Every frontend type that mirrors a backend enum. Add a row when a new one is mirrored.
const mirrored = [
  ["Role", "user/UserRole.java", "UserRole"],
  ["EquipmentStatus", "equipment/EquipmentStatus.java", "EquipmentStatus"],
  ["ReservationStatus", "reservation/ReservationStatus.java", "ReservationStatus"],
  ["PaymentOrderStatus", "payment/PaymentOrderStatus.java", "PaymentOrderStatus"],
  ["WorkOrderCategory", "workorder/WorkOrderCategory.java", "WorkOrderCategory"],
  ["WorkOrderPriority", "workorder/WorkOrderPriority.java", "WorkOrderPriority"],
  ["WorkOrderStatus", "workorder/WorkOrderStatus.java", "WorkOrderStatus"],
];

for (const [tsName, javaPath, javaName] of mirrored) {
  test(`${tsName} in types.ts matches the backend ${javaName} enum`, () => {
    const backend = javaEnumConstants(javaPath, javaName);
    assert.ok(backend.length > 1, `parsed only ${backend.length} constants from ${javaPath}`);
    assert.deepEqual(new Set(tsUnionMembers(tsName)), new Set(backend));
  });
}
