# class / async 实现笔记

各阶段的实现要点与交接事项. 钩子清单以 `HOOKS.md` 为准, 决策与进度以 `ROADMAP.md` 为准, 这里只记后续阶段需要知道的结构与坑.

## P1 语法与 AST (2026-10-24)

### 解析器结构

- `Parser` 持有 `classSyntax` (`ClassParser`) 与 `asyncSyntax` (`AsyncParser`) 两个包内对象, 上游文件里只有转发调用; 两者需要的 `Parser` 成员已放宽为包内可见 (见 HOOKS.md 第 3 节).
- 函数种类栈 (`ClassParser.FN_*`) 与 await 上下文栈 (`AsyncParser`) 都挂在 `Parser.PerFunctionVariables` 的构造与 `restore` 上: 进入函数前设置 `pendingKind` / `setPending`, 进入时压栈, 离开时出栈. 新的函数形态 (P2 的默认构造器, P9 的 async 驱动) 若不走 `createPerFunctionVariables`, 栈不会变.
- `super()` / `arguments` / `await` 的检查都找 "最近的非箭头函数" 的种类; 对象字面量方法是 `FN_PLAIN`, 不受 class 规则约束 (与上游行为一致).
- 词法: `TokenStream` 记录最后扫描的单词起点与是否含转义 (`wordBeg` / `wordEscaped`), `ClassParser` 用 `ts.wordBeg == ts.tokenBeg` 判断刚前瞻到的是不是单词 (上下文关键字 `static` / `get` / `set` / `async` / `extends` 均不能含转义).

### AST 形状 (P2 降糖的输入)

- `ClassNode` 继承 `Scope`, 类型 `Token.CLASS`. 声明 (`isStatement()`) 在外层作用域以 `let` 绑定类名; 有名字的类在自身作用域里再放一个 `CONST` 绑定 (类体内的类名不可赋值). `getSuperClass()` 是 `extends` 后的 LeftHandSideExpression, 在类作用域内解析 (可以引用类名, 会落入 TDZ).
- `ClassElement.getKind()`: `CONSTRUCTOR` / `METHOD` / `GETTER` / `SETTER` / `FIELD` / `STATIC_BLOCK`. 方法类元素的 `getValue()` 是方法的 `FunctionNode` (`isMethodDefinition()`, 生成器 / async 标志照常); 字段的 `getValue()` 是合成函数 (表达式闭包体, `return <initializer>`), 没有初始化器时为 null; static block 的 `getValue()` 是以块为体的合成函数. 三者都是严格模式.
- 键: `Name` / `StringLiteral` / `NumberLiteral` / `ComputedPropertyKey` / `PrivateName`. `getPropertyName()` 给出非计算键的属性名 (私有名带 `#`).
- 私有名: 声明在类体解析完后统一解析 (`resolvePrivateReferences`), 未声明的引用在最外层类结束时报错; getter + setter 可以配对, 其余重名报错. 引用节点是 `PropertyGet` (属性为 `PrivateName`) 与 `#x in obj` 的 `InfixExpression` (左操作数为 `PrivateName`).
- 匿名类名推断: `ClassNode.isAnonymous()` 与 `getInferredName()` 是 P2 的落点. 上游的函数名推断在 `IRFactory.inferNameIfMissing` (注释写着 "should also handle class names"), P2 在那里给 `ClassNode` 设推断名, 解析器不设.
- `ClassLowering.transform(parser, node)` 是 IRFactory 的唯一入口 (`case Token.CLASS`), P1 只报 `msg.class.not.supported`; P2 在此文件内实现降糖, IRFactory 不必再加钩子.

### P2 / P9 要接手的早期错误

- 以下 parse 阶段反例目前由编译期 "暂不支持" 拦下, 实现执行后必须在解析或降糖阶段补报: 把 class 表达式用作赋值目标 (`(class {}) = 1`, P2); async 函数 / 箭头函数的参数与函数体重名, 严格函数体配非简单参数, 把 async 箭头函数 / async 函数表达式 / `await` 表达式用作赋值目标, 对象 async 方法参数里的 `super()` (P9). test262 用例清单见 P1 会话的统计: 共 25 例, 位于 `language/expressions/assignmenttargettype`, `async-arrow-function`, `async-function`, `await`, `object/method-definition` 与 `language/statements/async-function`.
- `class A extends new B {}` 被 fork 的 JavaAdapter 扩展语法 `new X {}` 吃掉, test262 范围内没有用例; P5 (Java 继承) 时一并决定是否在 `extends` 后关闭该扩展.
- [x] eval 代码里引用外层类的私有名目前在解析期报未声明; 直接 eval 的私有名可见性留给 P3. (P3 已完成: 直接 eval 沿作用域链收集外层私有名, 附录 C Q13; 间接 eval 与 `Function` 构造器仍报未声明, 符合规范)
- `new super()` 与 `new super.x` 的区分未做, P2 降糖时确认.
- 解析器只前瞻 1 个 token: 表达式体的 async 箭头函数结束时, 紧随其后的那个 token 已在箭头函数的 await 上下文里扫描过 (`await` 会被当成关键字). 只在换行省略分号且下一行以 `await` 开头时可见, P9 处理.
- 顺带修好的上游崩溃: 对象字面量 `{ * ; }` 之类 `*` 后键不合法时, 原来把 null 传进 `GeneratorMethodDefinition` 抛 `IllegalArgumentException`, 现在报 `msg.bad.prop` (私有名 token 让 `{ *#m() {} }` 也走到这里, 见 HOOKS.md).

### test262 现状

- `test262.properties` 未改 (附录 C Q9), class 两目录只解析的结果由 `ClassSyntaxTest262ParseTest` 守住: 反例 1262 / 1262 拒绝, 正例 7101 / 7127 可解析, 26 例是上游生成器 `yield` 解析缺口 (附录 C Q10), 跳过 module 13 例与 decorators 24 例.
- 开关打开对关闭, 全部 test262 (language, built-ins, annexB, intl402, harness) 只解析对照: 正例无一例退步, 13690 个正例由不可解析变为可解析; 1 个反例 (`for-of/head-lhs-async-invalid.js`) 由放过变为拒绝; 101 个 parse 反例由拒绝变为放过, 其中 76 个带 async / class 特性标签 (测试套件跳过), 其余 25 个靠编译期 "暂不支持" 仍判为 SyntaxError (见上一节).
- `Test262SuiteTest` 全量 (`test262.properties` 未改): 失败集与基线相同; 有 9 个登记为失败的用例现在通过 (`await` 作标识符 / 标签, `yield` 与 `*` 之间换行, `for (async of ...)`), P6.1 重生成时会从 properties 里去掉.

## P2 ES2015 核心 (2026-10-25 完成, 子会话 rhino-p2)

### 降糖结构 (P3 的输入)

- IR: class 定义降为一个 `Token.CLASS` 表达式节点, `Node.CLASS_PROP` 挂 `ClassOp` (新文件). 定义节点 (`ClassOp.DEFINE`) 的子节点依次为: 超类表达式 (`hasHeritage` 时才有), 构造器 FUNCTION 节点, 每个方法元素一个 `Token.CLASS_ELEMENT` 节点 (键表达式 + 方法 FUNCTION 节点; 元素节点的 `CLASS_PROP` 是 int 标志: `ELEMENT_METHOD` / `GETTER` / `SETTER`, `ELEMENT_STATIC`, `ELEMENT_COMPUTED`). 有名字的类外面包一层 LETEXPR (ClassNode 自身作作用域, 类名为 const 绑定, 定义期间对类名的引用转 TDZ 原语), NodeTransformer 照常转为 SCOPEEXPR; 声明再包一层外层 `let` 绑定.
- 同一个 `Token.CLASS` 节点类型也承载其他原语, 由 `ClassOp.kind` 区分 (0-8): DEFINE, SUPER_CALL (`super(...)`, `arrayArguments` 时实参是数组, 用于默认派生构造器与展开), THIS (派生构造器里的 this), TDZ (类名或参数在初始化前引用, 恒抛 ReferenceError), CTOR_CHECK (类构造器体开头的 [[Call]] 检查), ITERATOR_REST, REQUIRE_OBJECT, ITERATOR_CLOSE, PARAM_SCOPE (后四个属于通用绑定修复, 见下). 每个后端只在表达式分派处加一个 `case Token.CLASS`: 解释器 `ClassInterpreter` (icode `CLASS_*`), 编译器 `ClassBodyCodegen`, V2 `interpreterv2/instruction/Class*`.
- 运行时全部在 `ClassRuntime`: `defineClass` (校验 heritage, 建 prototype 与构造器 F 并互连, 设 home object), `defineElement` (不可枚举方法 / 访问器, 静态元素定义在 F 上, 计算键按源码顺序求值一次), `superCall` / `superCallArray` (以 F.[[Prototype]] 与当前 new.target 构造并绑定 this, 重复调用抛 ReferenceError), `derivedResult` (对象 / undefined -> 绑定值 / 其他 TypeError), `checkConstructorCall`.
- 派生构造器的 this: `JSFunction.construct` 对派生构造器走 `ClassRuntime.constructDerived`, 传入 `ClassRuntime.DerivedThis` 作为 this (持有构造器 F 与绑定值); 构造器内与其中箭头函数 (经 lexicalThis 捕获同一对象) 的 this 读取走 THIS 原语, `super.x` / `super.m()` 经 `ClassRuntime.receiver`, 直接 eval 与调试器经 `unwrapThis`. 只有派生构造器 (及其箭头函数) 里的 `super(...)` 降为 SUPER_CALL, 其他位置 (对象方法, eval 代码) 照旧由 IRFactory 报 `msg.super.shorthand.function`. 解释器的 `DoNew` 不内联派生构造器 (`inlinesNew`), 基类构造器照常内联.
- 名称与源码: 匿名类按绑定名推断 (`ClassLowering.inferClassName`, 由 IRFactory 的 `inferNameIfMissing` 调用); 静态 `name` 方法覆盖推断名; 构造器函数的源码范围设为整个 class, `Function.prototype.toString` 返回类定义源码 (附录 C Q1 = A). `Function.prototype` 的 `caller` / `arguments` 访问器对 class 代码里的函数抛 TypeError (`JSDescriptor.classCode`, 由 `CodeGenUtils` 按 AST 是否在 ClassNode 内设置); 其他函数, 包括普通严格函数, 保持 Rhino 原行为 (上游 `ArgumentsTest` 的约定).
- T9: 脚本函数本来就按 new.target 的 prototype 创建 (`BaseFunction.createObject`); Object 在 new.target 不是自身时忽略实参 (`NativeObject.js_constructor` 一行钩子), Function 本来就按 new.target 创建. 其余内建 (WeakRef, ArrayBuffer, GeneratorFunction 等) 留给 P4.

### 通用修复 (与 class 无关, test262 class 目录的方法用例依赖)

- `BindingLowering` (新文件): 参数作用域 (参数默认值里的闭包看不到函数体的 var, `ParamScope` + PARAM_SCOPE 原语), 参数 TDZ (默认值引用自身或后面的参数), 参数数组解构按迭代器协议 (IteratorStep, 空位前进, rest 用 ITERATOR_REST, 结束时关闭), 只有 rest 或为空的对象模式也做 RequireObjectCoercible 与默认值, 生成器参数解构移入参数初始化块, for-of 语句在 break / return / throw 时 IteratorClose (`next` 自己抛错或完成时不关, `IdEnumeration.done`; GetIterator 留在循环作用域里, 也在 try 内, 编译模式在局部块入口把枚举局部变量清零; JS 1.7 的数组推导式 / 生成器表达式保持原样, 推导式是表达式, 放不下 try), 解构默认值与参数默认值里匿名函数 / 类的名字推断 (`DEFAULT_NAME_PROP`), 参数里引用 `arguments` 时要求活动对象.
- 其他上游缺陷: rest 参数在 bind 内联调用时漏掉绑定实参 (`CallFrame`), 绑定函数的 `isConstructor` (`BoundFunction`), NodeTransformer 把对象展开项变换两次 (生成器里展开中的 yield 登记两个恢复点, 编译模式跳到未初始化的 switch 项).
- 生成器 `yield` (附录 C Q10): ES6 生成器里 yield 是 AssignmentExpression, 逗号后 / 实参 / 条件分支 / 对象展开 / 计算键里不再要求括号 (JS 1.7 生成器保持原要求); `yield a, yield b;` 语句; `yield*` 后可换行; 逗号与冒号前的 yield 无操作数.
- 编译模式生成器的 yield 点 (Q10 放开解析后暴露的上游后端缺陷: 栈上的 int / `LookupResult` 等存进 `Object[]` 后类型丢失, VerifyError): 新文件 `classfile/StackSpills` 在保存 / 恢复处留空指令占位, `ClassFileWriter.stopMethod` 先跑一遍栈图分析得到每个栈项的类型, 再改写为装箱 / 拆箱 / CHECKCAST, 然后照常生成 StackMapTable. 另外参数里有 yield 的调用不走直接调用快速路径 (它把实参生成两遍, 标签重复标记).

### 给 P3 的接口

- 元素循环: `ClassLowering.define` 里字段 / static block / 私有成员现在报 `msg.class.not.supported`, P3 从这里接. 建议: 实例字段初始化器合成一个以 home object 为 prototype 的方法, 基类在构造器体开头 (CTOR_CHECK 之后) 调用, 派生类在 `ClassRuntime.superCall` 绑定 this 之后调用; static 字段与 static block 在 `defineClass` 之后按源码顺序以 F 为 this 调用; 计算字段名与方法键一起按源码顺序求值一次.
- 新原语照现有模式加: `ClassOp` 新 kind + `ClassInterpreter` 新 icode (接在 `CLASS_PARAM_SCOPE` 之后, 更新 `MIN_ICODE` 与 `ClassChainUniquenessTest`) + `ClassBodyCodegen` 分支 + V2 指令类 (Q11) + `ClassRuntime` 方法; 新 Node 属性接在 `DEFAULT_NAME_PROP` 之后.
- 派生构造器的 this 绑定点只有 `ClassRuntime.superCall` / `superCallArray` 一处 (字段初始化挂这里); 箭头函数里的 `super()` 绑定同一个 `DerivedThis`.
- `msg.class.not.supported` 的文案在 P2 改为 "暂不支持类字段, static 块与私有成员" (10 个 bundle); P3 完成后删除该 key 或改为只报剩余特性. (P3 已从 10 个 bundle 与 `CLASS_SYNTAX_KEYS` 删除; `ClassLowering.reportNotSupported` 保留给 `AsyncLowering`)

### 留给 P3 / P4 / P6 / P8 / P9 的事项

- [x] P3: 字段, static block, 私有名 (含 eval 里引用外层私有名), `ClassSyntaxTest262ParseTest` / `ClassSyntaxTest262CoreTest` 的 `LATER_PHASES` 逐步去掉 P3 特性. (P3 已完成, `LATER_PHASES` 只剩 async-functions / async-iteration; `ClassSyntaxTest262ParseTest` 本来就不跳过 P3 特性)
- P4: 内建构造器按 new.target 创建; `ClassSyntaxTest262CoreTest.KNOWN_FAILURES` 里 4 例 P4 (subclass-builtins/subclass-WeakRef ×2, subclass/builtin-objects/ArrayBuffer/regular-subclassing, GeneratorFunction/instance-prototype) 在 P4 修好后删除.
- P6.1: 重生成 `test262.properties` 时, 下面 "新通过的 test262 用例" 一节的用例从失败登记里去掉; eval 里的 new.target 与 super() (Q12) 相关用例保持失败.
- P8 上游 PR 候选 (与 class 无关, 可单独提): yield 解析 (Q10), `StackSpills` (编译模式生成器 yield 点), NodeTransformer 展开项二次变换, for-of 的 IteratorClose, 参数作用域与参数 TDZ, 参数数组解构的迭代器协议, rest 参数与 bind, Object 按 new.target 忽略实参.
- P9: `ClassSyntaxTest262CoreTest.KNOWN_FAILURES` 里 5 例 async 箭头函数 (cpn-...-from-async-arrow-function-expression ×4, heritage-async-arrow-function) 在 P9 修好后删除.

### 已知限制

见 `HOOKS.md` 第 8 节 "P2" (类声明外层绑定无 TDZ, super() 之前 eval 读 this 得 undefined, eval 里不能用 new.target 与 super() (Q12), 参数初始化顺序, 普通严格函数的 `caller` / `arguments` 保持 Rhino 行为, V2 无编译器, yield 点不保存 long / double 栈项).

### 验证

- 自带测试 (最终全量里的计数): rhino 模块 ClassSyntaxTest 22, ClassSyntaxParserTest 76, ClassInstructionsTest 14, ClassChainUniquenessTest 2, HooksRegistryTest 2, TokenUniquenessTest 4, AsyncSyntaxParserTest 20, MessageTranslationsTest 36 全部通过 (解释 / 编译两模式; V2 见附录 C Q11); tests 模块 `ClassSyntaxTest262CoreTest` (解释 / 编译各运行 2428 例, 各通过 2419, 其余 9 例是登记的 P4 / P9 已知失败) 与 `ClassSyntaxTest262ParseTest` (反例 1262 / 1262 拒绝, 正例 7127 / 7127 可解析) 通过.
- 微基准: class 方法调用对 function + prototype 写法 解释 -1.5%, 编译 +1.4%, 10% 硬门槛通过; 数值见 ROADMAP 附录 A.
- 全量 (JDK 21, 五个模块): rhino 4147 (0 失败, 4 跳过), rhino-xml 6, rhino-engine 43, rhino-tools 21 (1 失败, 同基线), tests 121078 (54 失败, 16 跳过); 失败集与附录 A 基线 55 项完全相同. 记录在 `build/upstream-sync/class-p2-20261025/` (git 忽略目录: `current-failures.txt`, `full-tests.log`, `unexpectedly-passing*.txt`, `bench-class.txt`).
- 门禁: `spotlessCheck`, `git diff --check`, `.python/generate_markdown.py --check` 通过; 钩子审计 (上游文件新增行全部带标记且不超过 100 字符, 共 330 行) 与 HOOKS.md 一致.
- 第一轮全量发现的回归 (已在提交前修复, 对应上游测试现在通过): 对象方法与 eval 里的 `super()` 不再报 SyntaxError (SuperTest 2 例, test262 `super-call` 相关 5 个文件) -> 只有派生构造器里的 `super()` 降糖; for-of 的迭代表达式离开了循环作用域 (ConstLetScopingTest) -> GetIterator 放回循环, 编译模式清零局部变量; JS 1.7 数组推导式里的 for-of 也包了 try (harmony ForOfTest 两模式) -> 只处理 for-of 语句; `Function.prototype` 受限访问器波及普通函数 (ArgumentsTest 2 例, `arguments-object/10.6-13-a-2/3`) -> 只限 class 代码.

### 新通过的 test262 用例 (P6.1 重生成时去掉失败登记)

`Test262SuiteTest` 报 "Test is marked as failing but it does not" 的文件共 974 个, P1 已有 47 个, P2 新增 927 个 (完整清单 `build/upstream-sync/class-p2-20261025/unexpectedly-passing-new.txt`). P6.1 用 `-DupdateTest262properties` 重生成时由工具去掉, 不必手工编辑. 来源: 用例或 harness 里用到 class (现在能执行), 参数 / 解构 / for-of 的通用修复, yield 解析. 按目录 (10 个以上的):

| 目录 | 个数 |
| --- | --- |
| language/expressions/object | 127 |
| built-ins/TypedArray/prototype | 93 |
| language/expressions/generators | 86 |
| language/statements/generators | 85 |
| language/statements/for-of | 64 |
| built-ins/Array/prototype | 62 |
| language/expressions/super | 47 |
| language/expressions/function | 39 |
| language/statements/function | 39 |
| language/statements/for | 36 |
| language/expressions/arrow-function | 33 |
| language/arguments-object | 32 |
| language/computed-property-names/class | 29 |
| built-ins/Set/prototype | 21 |
| built-ins/Function/prototype | 18 |
| language/expressions/assignment | 16 |
| language/statements/const, let, variable | 各 12 |
| built-ins/Iterator/prototype | 11 |
| language/statements/try | 10 |
| 其余 27 个目录 | 43 |

普通生成器 (附录 C Q10 要求列出) 182 个: `language/{expressions,statements}/generators` 171, `language/expressions/object/method-definition` 9, `language/expressions/yield` 2. 其中 160 个是 `generators/dstr` 下的参数解构用例 (两个目录各 80: `ary-*` / `dflt-ary-*` 各 22, `obj-*` / `dflt-obj-*` 各 18), 来自参数数组解构的迭代器协议与 RequireObjectCoercible 修复. 其余 22 个:

- yield 解析 (Q10): `expressions/generators/named-yield-spread-obj.js`, `expressions/generators/yield-spread-obj.js`, `expressions/generators/yield-star-before-newline.js`, `statements/generators/yield-spread-obj.js`, `statements/generators/yield-star-before-newline.js`, `expressions/object/method-definition/gen-yield-spread-obj.js`, `expressions/object/method-definition/yield-as-expression-with-rhs.js`, `expressions/object/method-definition/yield-as-expression-without-rhs.js`, `expressions/object/method-definition/yield-star-before-newline.js`, `expressions/yield/rhs-omitted.js`, `expressions/yield/rhs-primitive.js` (路径省略 `language/`).
- 参数 TDZ, 参数作用域与参数里的 `arguments`:`expressions/generators/dflt-params-ref-later.js`, `expressions/generators/dflt-params-ref-self.js`, `expressions/generators/scope-paramsbody-var-open.js`, `statements/generators/dflt-params-ref-later.js`, `statements/generators/dflt-params-ref-self.js`, `statements/generators/scope-paramsbody-var-open.js`, `expressions/object/method-definition/gen-meth-dflt-params-ref-later.js`, `expressions/object/method-definition/gen-meth-dflt-params-ref-self.js`, `expressions/object/method-definition/meth-dflt-params-ref-later.js`, `expressions/object/method-definition/meth-dflt-params-ref-self.js`, `expressions/object/method-definition/params-dflt-meth-ref-arguments.js`.

`ClassSyntaxTest262CoreTest` 不受 `test262.properties` 影响, 上面的清单只关系到 `Test262SuiteTest`.

## P3 字段, static block, 私有名 (2026-10-25 完成, 子会话 rhino-p3)

### 运行时结构

- T5 盘点结论: 可行, 不登记推翻. 私有元素表 (新文件 `PrivateElements`) 是 `ScriptableObject` 上一个独立的 volatile 字段 `privateElements`, 与 `SlotMapOwner` 的属性表无关: 按 `PrivateNameKey` 身份查找的两个小数组, 读不加锁, 添加时在 `synchronized (owner)` 里整表复制后发布 (与 fork 在 `SlotMapOwner.ThreadedAccess` 的做法一致, 不用 VarHandle, Android 24 可用). 不是 `ScriptableObject` 的 `Scriptable` (`NativeJavaObject` 等) 用 `PrivateElements` 里的弱引用标识表, Java 对象包装按被包装的 Java 对象记 (同一 Java 对象的不同包装共享私有元素, 与 `===` 一致). 反射, Proxy 陷阱, JSON, for-in, `Object.assign`, 展开都只看属性表, 所以看不到私有元素; freeze / preventExtensions 只改属性表, 安装与写入私有元素不受影响 (现行规范; stage 3 提案见附录 C Q14).
- 私有名的词法绑定: `ClassParser.declarePrivate` 给每个声明的私有名分配隐藏绑定 `#<名字>@<全局序号>` (源码标识符不可能以 `#` 开头, `@` 不能出现在标识符里; getter / setter 对共用一个), 作为 LET 符号放进 ClassNode 的作用域; 引用在类体结束时解析到本类, 外层类或 eval 上下文的绑定 (`PrivateName.getBinding`). 降糖时类作用域 (LETEXPR) 给每个绑定一个 PRIVATE_NAME 初值, 每次类定义求值新建 `PrivateNameKey`; 匿名类有私有名时同样建类作用域. 闭包, 嵌套类, 直接 eval 都走普通作用域链.
- 私有成员访问没有新的读写原语: `o.#x` 降为 `GETELEM(o, NAME(#x@n))`, `#x in o` 的左边降为 `NAME(#x@n)`; 赋值, 复合赋值, `++`, 解构目标, for-in / for-of 目标, 可选链, 带 this 的调用, 标签模板都沿用元素访问的 IR. `ScriptRuntime` 的 `getObjectElem` / `setObjectElem` / `getElemAndThis` / `getElemAndThisOptional` / `in` 在键是 `PrivateNameKey` 时转 `ClassRuntime` 的 PrivateGet / PrivateSet / 调用 / 私有 in. 键对象只出现在这些位置, 脚本拿不到.
- 私有方法与访问器: 函数放在 `PrivateNameKey` 上 (kind METHOD / ACCESSOR), 对象只记录类的品牌 (kind BRAND 的键, 实例品牌与静态品牌各一个, 每次类求值一个); `#m in o`, `o.#m`, `o.#g` 查品牌. 同一个类的实例共用同一个方法函数 (`a.#m === b.#m`).
- 类的内部槽放在构造器 F 的 `JSFunction.classData` (`ClassRuntime.ClassData`): 实例字段 (`FieldRecord`: 键为属性键或 `PrivateNameKey`, 初始化器方法, 是否按键命名), 待执行的静态元素 (字段与 static block 按源码顺序), 实例 / 静态品牌, 类名 (品牌报错用).
- 元素: 字段与 static block 沿用 CLASS_ELEMENT, 新标志 `ELEMENT_FIELD` (种类 3), `ELEMENT_PRIVATE` (键是私有名), `ELEMENT_NAMED` (计算键的字段值是匿名函数 / 类, 运行时按键命名; 非计算键在降糖时命名), `ELEMENT_NO_VALUE` (没有初始化器), `ELEMENT_BLOCK` (static block). 初始化器与 static block 各是一个方法 (home object 为 prototype 或 F, 所以 `super.x` 可用), 键与方法一起按源码顺序求值一次.
- 新原语 (ClassOp 9-11, icode `CLASS_PRIVATE_NAME` / `CLASS_INIT_FIELDS` / `CLASS_STATIC_INIT` 接在链尾): PRIVATE_NAME 新建私有名; INIT_FIELDS 在基类构造器体开头 (CTOR_CHECK 之后, 类有实例字段或私有方法时) 执行 InitializeInstanceElements (先品牌, 再按顺序定义字段); STATIC_INIT 包在定义与类名绑定的 SETCONST 外面, 类名绑定初始化之后加静态品牌并执行静态字段与 static block. 派生类在 `ClassRuntime.superCall` 绑定 this 之后 (重复 `super()` 的 ReferenceError 在此之前) 执行 InitializeInstanceElements. 字段用 [[Define]] (`defineOwnProperty`, 不触发原型上的 setter), 定义失败抛 TypeError.
- 报错的 realm: 私有元素操作失败 (品牌检查, 重复安装, 写私有方法, 缺 getter / setter) 抛执行该操作的代码所在 realm 的 TypeError 对象 (`ScriptRuntime.throwCustomError`, Java 侧是 `JavaScriptException`); EcmaError 会在 catch 处变成捕获方 realm 的错误, test262 的 `*-multiple-evaluations-of-class-realm*` 用例据此失败过. 基值是 null / undefined 与 `#x in` 非对象时与属性访问一样是 EcmaError.
- 直接 eval (附录 C Q13): `CodeGenUtils` 把 `ClassLowering.elementKind` (方法, 字段初始化器, static block; 构造器与普通函数为 -1) 写进 `JSDescriptor.classElement`. `ScriptRuntime.evalSpecial` 编译前调 `ClassRuntime.evalContext(scope, source)`: 源码含 `#` 时沿作用域链从 `LocalScope` 收集 `#..@n` 绑定 (内层优先), 并跳过箭头函数的活动对象取第一个非箭头函数的 classElement; 结果经 `CompilerEnvirons.classEvalContext` 交给 `ClassParser`: 私有名引用解析到收集的绑定, 顶层 `new.target` 放行并降为 undefined (这三种函数从不被构造), 字段初始化器与 static block 里引用 `arguments` 报 SyntaxError. 普通函数与构造器里的 eval 仍按 Q12 = A.
- 顺带修复 (test262 class 目录依赖, 与私有名无关的也一并修): 对象解构赋值里属性值是成员表达式时先求值目标引用再读属性 (`BindingLowering.assignsMember`, 上游先把值存进临时变量); 不在任何非箭头函数里的箭头函数用 `new.target` 报 SyntaxError (上游只看函数嵌套层数, `(0, eval)('() => new.target')` 被放过); `o?.#m()` 在 o 为 null / undefined 时结束可选链 (同样写法的 `o?.[k]()` 是上游缺陷, 未修, 见 HOOKS.md 第 8 节).

### 给 P4 / P5 / P6 / P9 的接口

- P4 (内建按 new.target 创建): 派生类的字段在 `superCall` 拿到父构造器返回的对象后安装 (`initializeInstanceElements(result, holder.constructor, cx)`), 内建子类的实例只要经 `superCall` 返回就得到字段与私有元素; 内建对象都是 `ScriptableObject`, 私有元素走字段表. P4 拆掉 `superCall` 里 "非 JSFunction 构造器按 new.target 改原型" 的 P2 脚手架时, 字段安装的位置不变.
- P5 (Java 继承, T6: 字段与私有名在 JS self 对象上): Java 父类构造完成后, 钩子层以 JS self 对象 (`ScriptableObject`, 原型为 X.prototype) 调 `ClassRuntime.initializeInstanceElements(self, F, cx)`, 不要传 Java 对象的包装 (公共字段会经 `putProperty` 写到 Java 对象上, 私有元素会进弱引用标识表). Java 回调 JS 方法时 this 要是 self 对象, 否则 `this.#x` 的品牌检查失败.
- P6.1: 重生成 `test262.properties` 时 `nonextensible-applies-to-private` 按 T10 排除 (附录 C Q14); 字段 / 私有名用例里依赖 eval 的已能通过 (Q13).
- P9 (async): `ClassSyntaxTest262CoreTest.KNOWN_FAILURES` 新增 14 例 P9 (私有 async 方法 / async 生成器方法 8 例, 字段计算键里的 async 箭头函数 4 例, static block 里的 async 函数 / 方法 2 例), 加上 P2 的 5 例共 19 例; async 方法作为类元素沿用 `defineElement` / `definePrivateMethod` (`newMethod` 已为生成器方法设 prototype, async 生成器方法同理); async 方法的 `elementKind` 返回 FN_METHOD, eval 规则即生效; static block 里的 `await` 已是早期错误. P9 解锁后 class 两目录还有 2078 例 (async 标志) 与 607 例 (async 特性) 要跑, 其中字段 56 例, 私有名 1354 例.

### 已知限制

见 `HOOKS.md` 第 8 节 "P3" (私有元素表的线程语义, Java 对象的私有元素, AOT 编译的 `classElement`, 上游的 `o?.[k]()`, V2 只有指令类).

### 验证

- test262 class 两目录 (`ClassSyntaxTest262CoreTest`, P3 起只跳过 async 与 T10): 解释与编译模式各运行 5700 例, 各通过 5677, 两种模式相同. 按 ROADMAP 1.4 分组: 核心 2428 / 2419 (同 P2), 字段 612 / 606, 私有名 2660 / 2652; 未通过的 23 例全部是 `KNOWN_FAILURES` (P4 4 例, P9 19 例, 其中 P3 新登记 14 例都要 async). 1.4 节的字段 673 例 = 运行 612 + async 标志 56 (P9) + module 5 (T10); 私有名 4016 例 = 运行 2660 + async 标志 1148 与 async 特性 206 (P9) + `nonextensible-applies-to-private` 2 (T10, 附录 C Q14). 首轮 31 例新失败已全部修复 (realm 10 例, eval 里的 new.target 4 例, 解构求值顺序 1 例, nonextensible 2 例按 T10 排除, 余 14 例登记 P9).
- `ClassSyntaxTest262ParseTest`: 反例 1262 / 1262 拒绝, 正例 7127 / 7127 可解析 (同 P2).
- 自带测试 (rhino 模块, 最终全量里的计数): ClassFieldsTest 12, PrivateNamesTest 15 (新), ClassSyntaxTest 22, ClassSyntaxParserTest 76, ClassInstructionsTest 18, ClassChainUniquenessTest 2, HooksRegistryTest 2, TokenUniquenessTest 4, AsyncSyntaxParserTest 20, MessageTranslationsTest 36 全部通过 (解释 / 编译两模式; V2 只有指令类单测, 端到端 0 例, 附录 C Q11).
- 全量 (JDK 21, 五个模块): rhino 4178 (0 失败, 4 跳过), rhino-xml 6, rhino-engine 43, rhino-tools 21 (1 失败, 同基线), tests 121078 (54 失败, 16 跳过); 失败集与 P2 基线 55 项完全相同, 无新增也无修复 (`.python/junit_failures.py` 对照, 记录在 `build/upstream-sync/class-p3-20261025/`: `current-failures.txt`, `full-tests.log`, `unexpectedly-passing*.txt`).
- 门禁: `spotlessCheck`, `git diff --check`, `.python/generate_markdown.py --check` 通过; 钩子审计 (上游文件新增行全部带标记且不超过 100 字符, 共 368 行) 与 HOOKS.md 一致.

### 新通过的 test262 用例 (P6.1 重生成时去掉失败登记)

`Test262SuiteTest` 报 "Test is marked as failing but it does not" 的文件共 1000 个: P1 47 个, P2 927 个, P3 新增 26 个 (清单 `build/upstream-sync/class-p3-20261025/unexpectedly-passing-new.txt`), P2 的 974 个仍全部通过. P6.1 用 `-DupdateTest262properties` 重生成时由工具去掉. P3 新增的 26 个 (路径省略 `language/` 与 `built-ins/`):

- static block 里 `await` 作绑定 / 引用的早期错误 (`static-init-await-*`, 原来因 "暂不支持" 报错而失败) 17 个: `expressions/{function,generators}/static-init-await-reference.js`, `expressions/object/ident-name-prop-name-literal-await-static-init.js`, `expressions/object/identifier-shorthand-static-init-await-valid.js`, `expressions/object/method-definition/static-init-await-{binding,reference}-{accessor,generator,normal}.js` (6), `statements/{const,function,let,try,variable}/static-init-await-binding-valid.js` (5), `statements/variable/dstr/{ary,obj}-ptrn-elem-id-static-init-await-valid.js`.
- `#x in obj` 4 个: `expressions/in/private-field-presence-{accessor,method}{,-shadowed}.js`.
- 私有方法的 `Function.prototype.toString` 4 个: `Function/prototype/toString/private-{,static-}method-class-{expression,statement}.js`.
- 顶层箭头函数里的 `new.target` 报 SyntaxError 1 个: `global-code/new.target-arrow.js`.

## P4 内建构造器按 new.target 创建 (2026-10-25 完成, 子会话 rhino-p4)

### 统一入口与快速路径

- T9 盘点结论: 可行, 不登记推翻 (附录 D "T9 落地方式"). 上游已把内建迁到 `ClassDescriptor` (构造器是 `JSFunction`, 构造代码拿到 new.target), 并有近似入口 `ScriptRuntime.findPrototype` / `setBuiltinProtoAndParent`; P4 把它们与脚本函数的 `BaseFunction.createObject` 统一到新文件 `BuiltinConstruction`, 上游文件只留钩子 (HOOKS.md 第 3 节 P4 行, 62 行).
- 两个入口: `BuiltinConstruction.prototypeOf(f, nt)` (内建构造器: GetPrototypeFromConstructor, 默认原型是 f 自己的 `prototype`) 与 `ScriptRuntime.createFromConstructor(cx, nt, scope, defaultProto)` (普通对象的 OrdinaryCreateFromConstructor, 脚本函数 / class 基类构造器的 this 经 `BaseFunction.createObject` 用它). `findPrototype` 两个重载转调 `prototypeOf`, 已经调用 `setBuiltinProtoAndParent` 的构造器由此一并套用; 其余构造器在建实例之前调 `prototypeOf` (样板 NativeMap 与 NativeError, 然后批量套用, 附录 D 每行的状态).
- 快速路径: new.target 就是构造器自身 (普通 `new X()`) 或没有 new.target (作为函数调用) 时直接取 X 的 `prototype` 字段, 不做属性查找也不算 realm; new.target 是 JSFunction 时同样读字段, 只有绑定函数 / Proxy / 宿主函数作 new.target 才 Get `prototype`.
- GetFunctionRealm (`functionRealm`): 绑定函数取目标, Proxy 取 target (已撤销抛 TypeError), 其他函数取声明作用域的顶层. new.target 的 `prototype` 不是对象时取默认原型: 同 realm 时先取 f 自己的 `prototype`; 否则 (或它不是对象) 在 new.target 所在 realm 里按 f 的名字取内建原型 (`TopLevel.Builtins` / `NativeErrors` 枚举名; 6 个原生错误共用的 `js_constructor` 都传 Error, 按名才分得开, 不必改 `NativeGlobal`), 名字不是内建名时取 `findPrototype` 传入的类型, 再退到同名类原型. 类型参数不能省: `Uint8Array.fromBase64` / `fromHex` 以静态方法自身为 f 执行构造代码 (首轮全量的 7 个 test262 文件与 `AdditionalUint8ArrayMethodsTest` 因此失败, 已修并在 `BuiltinSubclassingTest.typedArrays` 加用例).
- 内建构造器的 this: `JSFunction.construct` 在执行构造代码前总会建一个 this 对象, 内建构造器不用它. P4 让它经 `BuiltinConstruction.thisObject`: 脚本函数 (描述符 `isFunction()`) 走 OrdinaryCreateFromConstructor, 内建构造器得到与 P4 之前相同的对象, 不读 new.target. 首轮 test262 的 3 例新失败 (TypedArray 的 Symbol 实参, DataView 偏移, ArrayBuffer `maxByteLength`) 都是这个 this 提前调用了 new.target 的 `prototype` getter.
- 宿主构造器: `LambdaConstructor.construct` 与 `BaseFunction.construct` (非 JSFunction) 在 Java 侧建好对象后按 new.target 改原型 (`withPrototype`); Java 代码不知道 new.target, 对象此时还没有暴露给脚本.

### 特殊项

逐行状态见 ROADMAP 附录 D; 这里只记实现上需要知道的:

- Map / Set / WeakMap / WeakSet: 先设原型再装入; Map / Set 的装入改为 `addEntriesFromIterable` / `addValuesFromIterable`, adder 从新对象上 Get (子类覆盖的 `set` / `add` 生效), 上游原来取 realm 全局原型上的方法. 迭代器为 undefined 时忽略 (上游原有的宽松处理, 保留).
- RegExp: `regExpArgs` 实现构造器第 1-6 步 (IsRegExp 读 `Symbol.match`; 作为函数调用, 实参是正则 (或 `Symbol.match` 为真), 没有 flags 且 `pattern.constructor === RegExp` 时返回原对象; 类 RegExp 对象取 `source` / `flags`). `test` 在 exec 被覆盖时走 RegExpExec (`userTest`), 内建 exec 保留原来的快速路径. species 与 lastIndex 原来就对.
- GeneratorFunction: 生成器函数的 `prototype` 不再带 `constructor` (`BaseFunction.setupDefaultPrototype`); 上游缺陷, 普通生成器声明同样受益.
- ArrayBuffer 补 `Symbol.species`; DataView 取原型后重查 (`checkView`); TypedArray 非对象实参按 ToIndex (Symbol 抛 TypeError, 原来抛 `Error: invalid argument`).
- Proxy: ProxyCreate 不读 new.target (原来经 findPrototype 多一次可观察的 Get).
- Promise: 执行器运行之前取原型.
- 不可构造与只核对的 (Symbol, BigInt, %TypedArray%, Continuation, 绑定函数与 Proxy 的 [[Construct]]) 行为不变, 只加用例.

### P4.3 脚手架

`ClassRuntime.superCall` 里 P2 的 "父构造器不是 JSFunction 时构造后按 new.target 改原型" 收窄为 `superConstructor instanceof NativeJavaClass`, 注释写明 P5 (T6) 接管; P2 留在 `ClassRuntime` 里未用的 `createFromConstructor` / `prototypeFromConstructor` 删除 (由 `BuiltinConstruction` 取代). 其他非 JSFunction 父构造器 (绑定函数, Proxy, LambdaConstructor, FunctionObject) 都由自身的 [[Construct]] 按 new.target 创建, 不再需要构造后改原型.

### 给 P5 / P6 / P9 的接口

- P5 (Java 继承): `superCall` 里只剩 `NativeJavaClass` 的构造后改原型, P5 的 JavaClassInheritance 在钩子层接手时删掉这一处 (连同注释). 宿主用 `LambdaConstructor` 定义的构造器已能被 class 继承, P5 不必处理. 跨 realm 的原型规则 (`BuiltinConstruction.prototypeOf` / `functionRealm`) 可直接复用.
- P6.1: `Test262SuiteTest` 新通过的文件见下节, 重生成 `test262.properties` 时由工具去掉; `BuiltinSubclassingTest262Test` 跳过的 SharedArrayBuffer 等按 T10 (附录 E).
- P9 (async): `built-ins/AsyncFunction/instance-construct-throws.js` 是 `BuiltinSubclassingTest262Test` 唯一的已知失败 (附录 E). AsyncFunction / AsyncGeneratorFunction 构造器落地时: 用 `BaseFunction` 的 Function 构造路径 (经 `findPrototype` 自动按 new.target 取原型), async 函数没有 `prototype` 也不可构造; `class X extends Promise` 已按 new.target 创建 (执行器之前取原型), async 函数返回的 Promise 用 realm 的 %Promise%, 不受子类影响. Promise 子类的 `then` / `resolve` / `all` 等 species 行为原来就对.

### 已知限制

见 `HOOKS.md` 第 8 节 "P4" (TypedArray 对象实参 / ArrayBuffer 超大 `maxByteLength` / `RegExp.prototype.test` 的求值顺序, LambdaConstructor 构造代码看不到子类原型, Java 类留给 P5, WeakMap / WeakSet 的额外 species, E4X, 上游的 `new f(...args)` 内部错误).

### 验证

- test262 内建子类化 (`BuiltinSubclassingTest262Test`, 新, 解释 / 编译相同): `subclass-builtins` 72 个文件运行 70 通过 70 (`subclass-SharedArrayBuffer.js` 两例按 T10 跳过), `subclass/builtin-objects` 70 / 70 / 70, `built-ins` 下含 `newTarget` 的 219 个文件运行 171 通过 170 (跳过 SharedArrayBuffer 20, explicit-resource-management 13, Temporal 9, async-iteration 4, async-functions 1, iterator-helpers 1; 未通过的 1 例是 P9 已知失败 `AsyncFunction/instance-construct-throws.js`, 附录 E). 盘点基线两模式各 33 例失败, 全部修好 (P9 那 1 例除外).
- test262 class 两目录 (`ClassSyntaxTest262CoreTest`): 两模式各运行 5700 例, 各通过 5681 (P3 为 5677); 核心 2428 / 2423 (P2 / P3 为 2419), 字段 612 / 606, 私有名 2660 / 2652; 未通过的 19 例都是 P9 已知失败, P4 的 4 例已删除. 只解析 (`ClassSyntaxTest262ParseTest`): 反例 1262 / 1262, 正例 7127 / 7127 (同 P3).
- 自带测试 (rhino 模块, 最终全量里的计数): BuiltinSubclassingTest 18 (新), ClassFieldsTest 12, PrivateNamesTest 15, ClassSyntaxTest 22, ClassSyntaxParserTest 76, ClassInstructionsTest 18, ClassChainUniquenessTest 2, HooksRegistryTest 2, TokenUniquenessTest 4, AsyncSyntaxParserTest 20, MessageTranslationsTest 36 全部通过 (解释 / 编译两模式). P4 没有新消息 key (只用已有的 `msg.arraybuf.detached`, `msg.dataview.offset.range`, `msg.dataview.length.range`, `msg.arg.not.object`).
- 全量 (JDK 21, 五个模块): rhino 4196 (0 失败, 4 跳过), rhino-xml 6, rhino-engine 43, rhino-tools 21 (1 失败, 同基线), tests 121080 (54 失败, 16 跳过); 失败集与 P3 基线 55 项完全相同, 无新增也无修复 (`.python/junit_failures.py` 对照, 记录在 `build/upstream-sync/class-p4-20261025/`: `current-failures.txt`, `full-tests.log`, `unexpectedly-passing*.txt`). 首轮全量有 30 个新失败 (`Uint8Array.fromBase64` / `fromHex` 的 7 个 test262 文件 x 4 种组合与 `AdditionalUint8ArrayMethodsTest` 2 例), 原因是静态方法以自身为 f 执行构造代码, 默认原型漏掉了 `findPrototype` 的类型参数; 修好后重跑即上面的结果.
- 门禁: `spotlessCheck`, `git diff --check`, `.python/generate_markdown.py --check` 通过; 钩子审计 (上游文件新增行全部带标记且不超过 100 字符, 共 430 行; 唯一未带标记的新增行是 `ScriptRuntime.createFromConstructor` 方法前格式化要求的空行) 与 HOOKS.md 一致.

### 新通过的 test262 用例 (P6.1 重生成时去掉失败登记)

`Test262SuiteTest` 报 "Test is marked as failing but it does not" 的文件共 1047 个: P1 47 个, P2 927 个, P3 26 个, P4 新增 47 个 (清单 `build/upstream-sync/class-p4-20261025/unexpectedly-passing-new.txt`), 之前的 1000 个仍全部通过. P6.1 用 `-DupdateTest262properties` 重生成时由工具去掉. P4 新增的 47 个 (路径省略 `built-ins/`, 另注明 `language/` 与 `annexB/`):

- RegExp 12 个 (built-ins 11, annexB 1): `RegExp/call_with_non_regexp_same_constructor.js`, `call_with_regexp_match_falsy.js`, `call_with_regexp_not_same_constructor.js`, `from-regexp-like{,-flag-override,-get-ctor-err,-get-flags-err,-get-source-err,-short-circuit}.js` (6), `prototype/Symbol.matchAll/isregexp-{called-once,this-throws}.js`, 以及 `annexB/built-ins/RegExp/prototype/Symbol.split/Symbol.match-getter-recompiles-source.js`.
- 跨 realm 与 GetFunctionRealm 12 个: `NativeErrors/{Eval,Range,Reference,Syntax,Type,URI}Error/proto-from-ctor-realm.js` (6), `Function/internals/Construct/base-ctor-revoked-proxy{,-realm}.js`, `Function/prototype/bind/{get-fn-realm,get-fn-realm-recursive,proto-from-ctor-realm}.js`, `Proxy/construct/trap-is-undefined-proto-from-newtarget-realm.js`.
- WeakRef / FinalizationRegistry 6 个: `{WeakRef,FinalizationRegistry}/{proto-from-ctor-realm,prototype-from-newtarget-abrupt,prototype-from-newtarget-custom}.js`.
- ArrayBuffer 5 个: `ArrayBuffer/Symbol.species/{length,return-value,symbol-species-name,symbol-species}.js`, `ArrayBuffer/data-allocation-after-object-creation.js`.
- TypedArray 5 个: `TypedArrayConstructors/{ctors,ctors-bigint}/length-arg/{is-symbol-throws,toindex-length}.js` (4), `TypedArrayConstructors/ctors/typedarray-arg/throw-type-error-before-custom-proto-access.js`.
- DataView 3 个: `DataView/custom-proto-access-{detaches-buffer,resizes-buffer-invalid-by-length,resizes-buffer-invalid-by-offset}.js`.
- 生成器函数的 prototype 不带 constructor 2 个: `language/{expressions,statements}/generators/prototype-own-properties.js`.
- 其他 2 个: `Iterator/proto-from-ctor-realm.js` (`BuiltinSubclassingTest262Test` 按 iterator-helpers 跳过, `Test262SuiteTest` 照跑), `language/expressions/super/realm.js`.

`BuiltinSubclassingTest262Test` 与 `ClassSyntaxTest262CoreTest` 不受 `test262.properties` 影响, 上面的清单只关系到 `Test262SuiteTest`.

## P5 继承 Java 类与接口 (2026-10-25 完成, 子会话 rhino-p5)

### 钩子层结构

- 写法 (附录 C Q3 = A): `class X extends JavaClass {}`, `class X extends Interface {}`, `class X extends JavaAdapter(Base, I1, I2) {}` (第一个实参是类时它是超类, 其余是接口; 只有接口时超类是 Object). `JavaAdapter(...)` 只在实参全是 Java 类 / 接口时返回超类; 带实现对象的旧写法 `new JavaAdapter(Base, {...}, args)` 与 `new Interface({...})` 不变 (`legacyJavaAdapterStillWorks`).
- 上游文件只有钩子 (HOOKS.md 第 3 节 P5 行, 上游文件 19 行, 全部 fork-only D3): `JavaAdapter` 5 处 (超类工厂, 实例作 self, 方法查找, 生成代码里的两处早期存储), `WrapFactory` 2 处 (Java 对象回到实例), `JavaMembers` 1 个包内方法. fork 文件 `ClassRuntime` 另有 4 行带标记 (heritage 分派, this 未初始化的消息), 退役 class 族时它们要改挂到上游实现 (`AGENTS.md` 7.4: Java 继承永久留在 fork). P4.3 留在 `ClassRuntime.superCall` 的 Java 类脚手架已删除.
- 逻辑在 `org.mozilla.javascript.autojs6` 包: `JavaClassInheritance` (钩子入口与构造), `JavaSuperclass` (超类), `JavaPrototype` (超类的 prototype), `JavaSubclassObject` (实例), `JavaSubclass` (标记接口). 它们要用的包内 API 经 `org.mozilla.javascript.JavaInheritanceSupport` 转调 (适配器类生成与缓存, 可覆盖方法, 构造器重载选择, 不调用访问器的自有属性读取, 生成代码片段, Java 字段是否可写), 桥里没有自己的逻辑.
- 超类 `JavaSuperclass`: 每个顶层作用域按 "Java 类 + 接口" 一份 (所以两个继承 Thread 的类的 `Object.getPrototypeOf` 相同, `JavaAdapter(Thread, Comparable)` 每次求值也相同). 不可调用 (`msg.class.ctor.call`), 显示 Java 类的静态成员 (`X.MAX_PRIORITY`, 静态方法里的 `super.currentThread()`), `name` 是 Java 类名 (或 `JavaAdapter(a, b)`).
- 构造 (派生构造器的 `super(args)` 以 new.target 调超类的 [[Construct]]): 取 new.target 的 `prototype`; 沿原型链收集函数名 (到 `JavaPrototype` 为止, 跳过 `constructor`), 可覆盖的进签名, 与 final 方法同名的报 TypeError; `JavaInheritanceSupport.adapterClass` 按 (超类, 接口 + `JavaSubclass`, 方法名) 取或生成适配器类 (`JavaAdapter.createAdapterCode`, 类名前缀 `classadapter`, 缓存在顶层作用域的 `ClassCache`); 新建实例 (原型 = new.target 的 prototype); 在公有与受保护的基类构造器里做重载选择 (`NativeJavaMethod.findFunction`; `JavaMembers` 只列公有构造器, 所以自己枚举), 实参按 Rhino 互操作规则转换, 调适配器构造器 `(实例, factory, 实参...)`. 适配器构造器在调 Java 构造器之前先存 delegee / self / factory (`storeEarly`), 末尾的 `createAdapterWrapper` 把适配器对象交给实例.
- 方法派发: 适配器方法 `getFunction(delegee, name)` 转 `JavaClassInheritance.method`: 从实例沿原型链找数据属性 (不调用访问器, 不需要 Context), 是函数就直接返回; 否则返回延迟函数, 调用时在 Context 里 Get (访问器, 后来赋给实例的方法), 没有则报 `msg.java.class.abstract`, 不是函数报 `msg.java.class.override.not.function`. 适配器方法开头 `attachEarly` 把 Java 对象交给实例 (Java 构造器调用被覆盖的方法时, 实例已能读 Java 成员). 参数与返回值转换沿用 JavaAdapter (`callMethod`, `convertResult`).

### 返回对象形态 (附录 C Q4 = A)

- `new X()` 得到 `JavaSubclassObject`: 普通 `ScriptableObject`, 实现 `Wrapper` (`unwrap` 是适配器对象, 传给 Java API 即是它). 原型链: 实例 -> X.prototype -> (JS 超类的 prototype ...) -> `JavaPrototype` -> Object.prototype. `Object.prototype.toString` 的标签是 `JavaObject`, `typeof` 是 object.
- 实例自己的: 字段 (P3 的 [[Define]]) 与赋给它的新名字是自有属性; 私有元素在实例的私有元素表 (P3 的 T5, `ScriptableObject` 字段), `#x in o` 成立. JSON / for-in / `Object.keys` 只看到这些.
- Java 成员在 `JavaPrototype`: start 是实例时, 查适配器对象的 `NativeJavaObject` 视图 (isAdapter, 含受保护成员); 被覆盖的方法给 Java 实现 (`super$m`), 抽象的不给 (否则得到回调实例自己的适配器方法, 无限递归); 适配器内部成员 (factory, delegee, self, `super$*`) 不显示. 赋值: 可写字段与有 setter 的 bean 属性写到 Java 对象, 其他名字建实例的自有属性 (`assignmentsAndLookups`).
- `super.m()`: 读 super 属性以 this 为 start, 直接得到 Java 实现; 方法调用时 Rhino 以 super 对象为 start 查找 (上游 `getPropAndThis` + `CALL_ON_SUPER`, 普通 class 的父类 getter 也收到原型对象作 this), 所以 `JavaPrototype` 在 start 是它自己且名字是 Java 实例方法时返回延迟函数 (每个名字缓存一个), 调用时以收到的 this 查找.
- 同一性: Java 返回或回调传入的适配器对象经 `WrapFactory` 钩子 (`selfOf`, 读生成类的 `delegee` 字段) 还原为同一个实例, 所以 `list.get(0) === k`, 回来的对象仍 instanceof X, 字段与私有名都在 (`javaApisGetTheJavaObject`, `implementsSeveralInterfacesWithJavaAdapter`).
- instanceof: `x instanceof X` 走 JS 原型链; `x instanceof java.lang.Thread` / `Runnable` 走 `NativeJavaClass.hasInstance` (解包 Wrapper). 两者都成立.
- toString / equals / hashCode: Object 的非 final 方法都可覆盖, Java 集合 (HashSet) 与 `String.valueOf` 用覆盖; `String(x)` 走原型链上的 toString.

### 决定与理由

- 抽象方法未实现: 被调用时 TypeError (`msg.java.class.abstract`, 带声明它的 Java 类名). 不在类定义时检查: heritage 先于类元素求值, 中间可以有 JS 超类, 方法也可以在定义后加到原型上; 不在构造时检查: Java 的抽象类 / 接口常有用不到的方法, 惯用法是只实现会被调用的监听器方法, 旧写法 `new JavaAdapter` / `new Interface({...})` 也是调用时才发现, 构造时检查会让这类部分实现报错.
- 覆盖 final 方法: 首次构造时 TypeError (适配器类此时按方法名生成; 静默忽略会让人以为覆盖生效). 继承 final / 非 public 类, 基本类型或数组: 类定义时 TypeError.
- 超类工厂只在实参全是 Java 类 / 接口时启用 (最后一个实参不是 Java 类, 或含对象字面量, 都走旧写法); 类必须是第一个实参 (`msg.java.adapter.class.first`), 重复报 `msg.java.adapter.dup`, 两个类沿用上游的 `msg.only.one.super`, 非 Java 类实参沿用 `msg.not.java.class.arg`.
- 构造器没有匹配的重载: TypeError `msg.java.class.no.ctor` (带实参类型). super() 之前读 this: ReferenceError `msg.java.class.this.uninit` (说明 Java 对象由 super() 创建).
- 实现约束: 不放宽 `JavaAdapter.getAdapterClass` 的可见性 (钩子行超过 100 字符会被格式化拆成无标记的行), 在桥里照抄 4 行缓存逻辑; 生成代码里按类名前缀认类适配器, 不给 `createAdapterCode` 加参数, 上游签名不变.
- 桌面 JVM 上 JDK 类的受保护字段不对未命名模块开放 (`InaccessibleObjectException`), 该适配器类退回只有公有成员的视图并记住; 按异常类名判断, 不在 Android 上引用这个类.

### 缓存与线程回调

- 适配器类缓存: 键是超类, 接口 (含 `JavaSubclass`) 与被覆盖的方法名 (元数统一记 0, 只按名字); 同一 class 定义多次求值, 或两个类覆盖同一组名字, 共用一个适配器类 (`adapterClassIsCached`). 缓存在顶层作用域的 `ClassCache` (`isCachingEnabled` 关闭时每次生成); 每个适配器类的派发表与构造器缓存在 `JavaSuperclass`.
- 线程回调: 适配器的 factory 是构造时的 `cx.getFactory()`. Java 线程 (Thread.run, 线程池) 调用被覆盖的方法时, `JavaAdapter.callMethod` 在当前线程已有 Context 时直接调用, 否则经 `factory.call` 新建 Context, 与旧 JavaAdapter / 接口适配器相同 (`callbacksFromJavaThreads`, `extendsThread`). 宿主上的关系 (只读核对): `AndroidContextFactory.makeContext` 给新 Context 的是工厂的 `AndroidContextFactory.WrapFactory`, 不是脚本引擎的 `RhinoJavaScriptEngine.WrapFactory`, 所以这类线程里 Java 返回的 View 没有 ViewExtras 包装 (与现有 `new java.lang.Thread(new java.lang.Runnable({...}))` 相同); 新 Context 是解释模式, `observeInstructionCount` 的中断检查照常. 脚本自己 start 的 Java 线程不登记 `RuntimeResourceScope`, 与旧写法一样由脚本负责结束, 宿主推荐的仍是 threads 模块. P7.2 用例覆盖.
- 实例的私有元素与字段的线程语义同 P3 (添加在对象监视器下, 不保证跨线程一致).

### P5.2 Android 路径 (只读核对宿主)

- 加载: `JavaAdapter.loadAdapterClass` -> `cx.createClassLoader(applicationClassLoader)` -> `AndroidContextFactory.createClassLoader` 新建 `AndroidClassLoader` (共用缓存目录, 不清空, H26) -> `defineClass` 把字节码放进临时 zip, 转 dex (宿主 `ClassFileDexer` / D8) 后用 DexClassLoader 加载, 加载后删除临时文件. 类适配器与旧 JavaAdapter 走同一路径; fork 只多了两段无分支的字节码 (`storeEarly` 的 3 次 PUTFIELD, `attachEarly` 的 1 次 INVOKESTATIC), Android 上 ClassFileWriter 生成 48 版本 (无 StackMapTable) 不受影响.
- 引用: 适配器类引用 `org.mozilla.javascript.JavaAdapter`, `autojs6.JavaSubclass` 与 `autojs6.JavaClassInheritance.attach`, 都由父加载器提供; 宿主 proguard 的 `-keep class org.mozilla.javascript.** { *; }` 覆盖 `autojs6` 包 (宿主目前 release / debug 都 `isMinifyEnabled = false`); `selfOf` 只反射生成类自己的公有字段 `delegee`. 宿主 `AndroidClassLoader.loadClass` 先查已加载的 dex 再查父加载器, 继承 `runtime.loadDex` / `loadJar` 加载的类时适配器能否解析到它, 与旧 JavaAdapter 相同, 列为 P7 用例.
- 缓存: `ClassCache` 跟着顶层作用域, 宿主每次运行脚本是新的顶层作用域, 所以每次运行里每个签名的首次构造要 D8 一次 (同一次运行内不重复), 量级与一次 `new JavaAdapter` 相同, P7 测量.
- 兼容: 不用 API 24 之后的类与方法 (`Method.isDefault` 是 API 24; `InaccessibleObjectException` 只比较类名; 不用 `Map.of` / `ClassValue`).
- 结论: 继承 Java 类在宿主上可用不需要改宿主. 可选的宿主相关项: View 子类实例是否带 ViewExtras 扩展 (附录 C Q15, P7 开始前拍板); 若 P7 测得每次运行的 D8 开销明显, 再议宿主按字节码哈希缓存 dex (涉及 H26 的缓存目录规则); 文档在 P7.4. 打包 APK (inrt) 与混淆下的可用性已作为注记写进 roadmap P7.

### 给 P6 / P7 / P9 的接口

- P6: test262 不涉及 Java 继承 (fork 扩展); P5 不改 class 语义, test262 计数不变 (见验证). 全量回归里 `JavaClassInheritanceTest` 计入 rhino 模块.
- P7: 设备用例 (`RhinoClassSyntaxDeviceTest` 的 Java 部分): `extends java.lang.Thread` (start / join 与 Java 线程回调), `extends android.os.Handler` (handleMessage 在主线程 Looper), `extends java.lang.Runnable` 交给 `View.post` / `Handler.post`, `extends JavaAdapter(java.lang.Object, java.lang.Runnable, java.lang.Comparable)`, ui 模式里继承 View 类 (覆盖 onDraw / onTouchEvent, 加入布局; 是否带 ViewExtras 由 Q15 定), 继承 `loadDex` / `loadJar` 加载的类, 同一组用例在 inrt 打包 APK 里跑; API 24 (legacy dx) 与 API 35; 记录每个签名首次构造的 D8 耗时. Java 线程里没有引擎 WrapFactory 的行为照旧, 只在文档里说明.
- P9: async 方法覆盖 Java 方法时, 适配器得到 Promise 并按 Java 返回类型转换 (void 丢弃, Object 得到 Promise 对象, 其他类型转换失败报错); P9 定是否给专门的错误消息或在文档说明 "Java 拿到的是 Promise". Java 线程经 `factory.call` 进入的回调里产生的微任务何时执行, 随 P9 的微任务驱动 (D13 / D14) 一并定.

### 已知限制

见 `HOOKS.md` 第 8 节 "P5" (构造后新增的方法名对 Java 不可见, 非可写 Java 名字的赋值只对 JS 可见, default 方法, 桌面 JDK 的受保护成员, Symbol 键的 super 调用, 类实例作旧写法的实现对象, 每个顶层作用域的适配器类缓存).

### 验证

- 自带测试 (rhino 模块, 解释 / 编译两模式): `JavaClassInheritanceTest` 20 个测试方法 (新, 见 HOOKS.md 第 5 节), classsyntax 包其余测试与 `MessageTranslationsTest` 36 (含 54 个 class / async key) 全部通过; `HooksRegistryTest` 通过 (钩子 453 行: class syntax 403, async 50, P5 新增 23 行). 全量之后改了超类工厂的判定 (实参里有任何非 Java 类的脚本对象就走旧写法) 并补一条旧写法用例, 重跑 `:rhino:test` 4216 例 0 失败 (4 跳过), `:tests:test` 的 `DoctestsTest` (含 `javaadapter.doctest`) 与 `StringifyJavaObjectsTest` 153 例通过 (日志 `build/upstream-sync/class-p5-20261025/rhino-rerun.log`).
- test262 (P5 不改 class 语义, 与 P4 相同): `ClassSyntaxTest262CoreTest` 两模式各运行 5700 通过 5681 (核心 2423 / 2428, 字段 606 / 612, 私有名 2652 / 2660; 未通过的 19 例都是 P9); `ClassSyntaxTest262ParseTest` 反例 1262 / 1262, 正例 7127 / 7127; `BuiltinSubclassingTest262Test` `subclass-builtins` 70 / 70, `subclass/builtin-objects` 70 / 70, `built-ins` 含 newTarget 的 171 运行通过 170 (P9 1 例).
- 全量 (JDK 21, 五个模块, 2026-10-25 15:55 起): rhino 4216 (0 失败, 4 跳过), rhino-xml 6, rhino-engine 43, rhino-tools 21 (1 失败, 同基线), tests 121080 (54 失败, 16 跳过); 合计 125366 例 55 失败, 与 P4 基线 55 项完全相同, 无新增也无修复 (`.python/junit_failures.py` 对照, 记录在 `build/upstream-sync/class-p5-20261025/`: `current-failures.txt`, `full-tests.log`, `unexpectedly-passing.txt`). `Test262SuiteTest` 登记为失败但通过的文件仍是 1047 个, 与 P4 清单相同 (P5 没有新增).
- 门禁: `spotlessCheck`, `git diff --check`, `.python/generate_markdown.py --check` 通过; 上游文件新增行全部带标记且不超过 100 字符, 未带标记的新增行只在 fork 文件 `ClassRuntime` (`uninitializedThis` 方法体).
- 中途暂停 (2026-10-25 16:16, 维护者流量通知) 不影响结论: 暂停前启动的全量在暂停期间跑完, 恢复后对照并重跑了全量启动后改动的部分.

## P6 test262 解锁与全量回归 (2026-10-25, 子会话 rhino-p6)

### properties 重生成后的状态

- 输入改动只有两处: `Test262SuiteTest.UNSUPPORTED_FEATURES` 去掉 `class` / `class-fields-private` / `class-fields-public` 并加 T10 的 `decorators` / `nonextensible-applies-to-private` (钩子 3 行), properties 里 class 两目录行首的 `~`; 其余全部由 `RHINO_TEST_JAVA_VERSION=17 ./gradlew.bat :tests:test --tests org.mozilla.javascript.tests.Test262SuiteTest -DupdateTest262properties=all` 生成. 注意两点: `tests/build.gradle` 只在 `RHINO_TEST_JAVA_VERSION=17` 时允许重生成 (测试 JVM 换成 JDK 17, Gradle 用 `E:/.gradle/jdks` 里自动下载的 17); 属性值要写 `all` 或不带值, `=true` 会把 rollup / stats / unsupported 都关掉, 生成的文件面目全非.
- 重生成跑三种模式 (解释, 编译, 调试器), 约 19 分钟. class 两目录在三种模式下结果相同, properties 里没有模式标签.
- class 两目录: 通过 5681, 登记 2745 = P9 2704 + T10 41 (ROADMAP P6.1 证据与附录 E). 子目录全是 async 时工具写成一行汇总 (如 `async-gen-method 94/94 (100.0%)`), 不带 `{unsupported: ...}` 标签; 要按原因统计, 用文件的 features / flags 重新归类 (见下面的工具).
- 自有执行测试保留: `ClassSyntaxTest262CoreTest`, `BuiltinSubclassingTest262Test`, `ClassSyntaxTest262ParseTest` 与 properties 的结果逐项对得上 (通过数相同, 已知失败相同), 它们比 properties 更严 (已知失败通过时报错, 按核心 / 字段 / 私有名分组计数), 继续作为 fork 的阶段验收; `Test262SuiteTest` 只在失败时报错.
- 与环境有关的登记: JDK 17 的 Unicode 版本较旧, RegExp property-escapes 25 个与 identifiers 14 个在 JDK 21 通过但保持登记 (JDK 21 全量只打印 "marked as failing but it does not"); 本机 `core.autocrlf=true` 让 test262 检出为 CRLF, `line-terminator-normalisation-LF.js` 登记为失败. 以后在本机重生成结果一致; 在 LF 检出 / JDK 17 的机器上只会多出 "marked as failing" 的提示, 不会失败.
- 附录 A 的 7 个既有 test262 基线差异随重生成写进 properties, 全量对照从 55 项降为 27 项 (rhino-tools 1, tests 26). 它们的行为没有变, 同步时仍按 `AGENTS.md` 第五节最后一条核对 `__proto__` 定制.
- class 两目录之外, 52 个带 class 特性标签的用例运行后失败, 根因都不在 class 实现 (ROADMAP P6.1 证据逐类列出). 其中两类会影响 class 的常见写法, 登记附录 C Q16 (实参展开 `f(...args)` / `super.m(...args)` / `new F(...args)` 在上游各后端未实现) 与 Q17 (逻辑赋值 `&&=` 等不短路, 私有名同样).

### V2 模式开关

- `-Drhino.test262.interpreterV2=true` (Gradle 自动把 `rhino.*` 系统属性传给测试), 实现在 `tests/.../InterpreterV2Mode.java`, `Test262SuiteTest.TestMode.V2` 与 `getResult` 的模式计数各一处钩子. 只有 Context 能用 V2 编译脚本时才加入矩阵; 现在打印 "Interpreter V2 mode (-Drhino.test262.interpreterV2) is not available, 0 cases run: java.lang.IllegalStateException: Unknown optimization level." (`EvaluationMethod` 没有 -2 级别; 补上之后还要 IR 到 V2 的编译器, 附录 C Q11).
- 上游编译器合入后: 先跑 `-Drhino.test262.interpreterV2=true` 看 V2 的失败, 再用 `-DupdateTest262properties=all -Drhino.test262.interpreterV2=true` 重生成 (properties 会出现 `v2` 标签). 如果上游自己在 `TestMode` 加了 V2 模式, 删掉 fork 的 `V2` 与 `InterpreterV2Mode` (按 `AGENTS.md` 7.4 的思路, 以上游为准), `getResult` 的计数改回上游写法.

### 给 P7 / P8 / P9 的接口

- P7: 本阶段没有改 `rhino/src/main/java`, jar 内容与 P5 相同. 附录 C Q15 = A 已写成 ROADMAP P7.2a (查找顺序 JS 类成员 > Java 成员 > 宿主扩展, 函数重绑定到宿主包装, 链式返回映射回实例, 受保护成员与 `super$m` 仍经适配器视图, fork JVM 单测用自定义 WrapFactory). P7.4 文档要写明的限制按 Q16 / Q17 的拍板结果.
- P8 (上游 PR 拆分): "test262 解锁" 提交在干净的上游克隆上自己重生成 properties (同样 `RHINO_TEST_JAVA_VERSION=17` 与 `=all`), 不要拷贝 fork 的 properties: fork 的文件里有 `__proto__` 定制与本机 CRLF 的登记, 上游没有这些差异. 该提交只带 `UNSUPPORTED_FEATURES` 去掉三个 class 特性那部分; `decorators` / `nonextensible-applies-to-private` 是否改为 unsupported 由上游评审定 (不改则这 26 个用例以普通失败登记, class 两目录同样只剩 P9 / T10). fork-only 不进 PR: `autojs6` 包与 P5 的 23 行钩子, V2 开关 (`InterpreterV2Mode` 与 `TestMode.V2` / `getResult` 两处, 共 4 行), fork 自有的三个 test262 执行测试 (阶段管理用, 上游以 properties 为准).
- P9 (async 解锁时的重生成步骤): 1) `Test262SuiteTest.UNSUPPORTED_FEATURES` 去掉 `async-functions` / `async-iteration` (钩子带 `// AutoJs6: async`, 登记 HOOKS.md); 2) `Test262SuiteTest` 现在把 `flags: [async]` 的用例一律当作不支持的环境跳过 (`hasFlag("async")` 两处), class 两目录里有 2078 个这种用例, 要让它们运行必须给 `Test262SuiteTest` 加 async 用例的支持 (加载 `doneprintHandle.js`, 执行后排空微任务, 按 `Test262:AsyncTestComplete` / `Test262:AsyncTestFailure` 判定), 否则只能解锁没有 async 标志的那部分; 3) properties 里 async 的整目录排除去掉 `~` (`language/expressions/{async-function,async-generator,await}`, `language/statements/{async-function,async-generator,for-await-of}`, `built-ins/{AsyncFromSyncIteratorPrototype,AsyncFunction,AsyncGeneratorFunction,AsyncGeneratorPrototype,AsyncIteratorPrototype}`; `AsyncDisposableStack` / `await-using` / `using` 属 explicit-resource-management, T10, 保留); 4) 用 `-DupdateTest262properties=all` (JDK 17) 重生成, 与重生成前逐文件对比 (工具见下), 新增失败必须查明, async 范围内只允许 T10; 5) `ClassSyntaxTest262CoreTest.LATER_PHASES` 清空, 两个 `KNOWN_FAILURES` (19 + 1) 删除, 附录 E 的 P9 部分删除.
- P9 (NativePromise): P6.5 干跑看到上游 #2477 (16e143788, 还没合进 fork) 给 NativePromise 加了 Java 侧接口: `NativePromise.create(VarScope)`, `resolve` / `reject(cx, s, value)`, `onFulfill` / `onReject` / `onResolution(cx, Consumer)` (回调经 `cx.enqueueMicrotask`), `getState()` / `getResult()` / `isHandled()` 与 `enum State`, 并重写了 thenable 解析. async 驱动 (T7) 建 promise 与订阅 await 结果可以直接用这组接口, 不必自写 capability; P9 开工前先做一次真同步把它合进来 (审计归 B 类, 合并后跑全部自带测试). fork 的 NativePromise 钩子 (构造器取原型的 2 行) 不在它改动的行上, 干跑时自动合并.
- 下次真同步: P6.5 干跑 (HEAD 3d454cdd0 对上游 155aaaf47) 只有 `test262.properties` 冲突 (2 处 10 行), 按 AGENTS.md 第三节第 9 条取上游版本后重生成, 再用 `propdiff.py` 对照; 钩子行全部自动保留 (460).
- 工具 (不入库, 放在共享笔记目录 `rhino-p6-tools/`): `propdiff.py` (把两份 properties 按文件展开并对比: 解锁, 新增失败, 标签变化, class 两目录剩余登记), `classify.py` (按 features / flags 把登记的文件归到 P9 / T10 / 仍运行), `reconcile.py` (与 "marked as failing" 清单对照), `run262.py` (用 Rhino shell 单跑 test262 文件, 解释 / 编译 x 严格 / 非严格, 可用 `RUN262_JAVA` 换 JDK).

### 已知限制

见 `HOOKS.md` 第 8 节 "P6" (JDK 17 生成与 Unicode, CRLF 检出, 既有基线差异写进 properties, 实参展开与逻辑赋值 (Q16 / Q17), V2 0 例).

## P6.6 / P6.7 实参展开与逻辑赋值短路 (2026-10-26, 子会话 rhino-p6b)

附录 C Q16 = B / Q17 = B. 两项都与 class 无关, 是上游缺口的通用修复, 标记沿用 `// AutoJs6: class syntax` (同 P2 的 yield 修复), 钩子与新文件见 HOOKS.md 第 3 / 4 节的 P6.6 / P6.7 行.

### 实参展开 (P6.6)

- IR: `IRFactory.transformFunctionCall` / `transformNewExpr` 末尾的 `SpreadCall.lower` 在有展开实参时把全部实参 (含 JavaAdapter 写法的初始化对象) 移进一个数组字面量 (`NUMBER_OF_SPREAD` / `DESTRUCTURING_ARRAY_LENGTH` 照数组字面量的写法), 作为调用唯一的 `DOTDOTDOT` 实参. 数组字面量本来就从左到右求值, 按迭代器协议展开每个展开值, 遇到异常即停, 所以求值顺序与中途异常都不用另写; callee 与 this 仍是调用节点的第一个子节点, 在实参之前求值.
- 解释器: `CodeGenerator` 求值数组字面量 (`SpreadCall.argument`), `SpreadCall.emit` 发射 5 个 icode, 栈记账同一个实参. `SPREAD_CALL` / `SPREAD_CALL_ON_SUPER` 注册到 CALL 的指令类 (`DoCallByteCode`), 钩子在 `frame.stackTop -= indexReg` 之后把数组元素变成 bound 实参 (绑定函数已有的机制) 并把 op 改回 `CALL` / `CALL_ON_SUPER`: 解释函数仍走内联帧, 栈深, continuation, 调试回调都同普通调用 (`SpreadCallTest.interpretedCalleesStayInline`: 3000 层递归, continuation 捕获与恢复). 第一个实参写回数组所在的栈位置, continuation 恢复时在那里放结果. `SPREAD_NEW` (含 `new eval(...)`), `SPREAD_CALLSPECIAL` (可能的直接 eval, 行号在索引寄存器), `SPREAD_REF_CALL` 是自有指令类, 不内联.
- 编译器: `generateCallArgArray` 是普通调用, super 调用, 可选调用, new, eval, REF_CALL 共同的实参数组出口, 展开调用在这里生成数组字面量再调 `SpreadCall.args` (`NativeArray` -> `Object[]`, 空洞为 undefined). `OptTransformer.detectDirectCall` 跳过展开调用 (直接调用要静态的实参个数).
- 不经 `Function.prototype.apply` / `Reflect.apply` / `Reflect.construct` (Java 层直接调用); `super.m(...a)` 的 this 与 home object 同普通 super 调用, `new F(...a)` 的 new.target 是 F, `super(...a)` 仍由 P2 的 `ClassLowering.transformSuperCall` 处理.
- 计时 (附录 C Q19, 证据 `bench-spread.txt`): JDK 21, Rhino shell, `f(...a)` 对 `f.apply(null, a)`, a 为 8 个元素, 20000 次调用一轮, 31 轮交替取中位数, 两次运行. 解释模式 1531 / 1808 ns 对 617 / 678 ns (2.48 / 2.67 倍), 编译模式 960 / 1240 ns 对 64.5 / 102 ns (14.9 / 12.2 倍). 慢 2 倍以上的原因: 耗时几乎都在上游数组字面量 `[...a]` 的迭代协议 (每个元素一次 `next` 调用与一个结果对象, 再经 `NewLiteralStorage` 存进新数组), 编译模式 `[...a]` 单独 679 ns, `f.apply(null, [...a])` 800 ns, `f(...a)` 838 ns, 展开调用本身几乎不加开销. 规范要求数组展开可观察 (`SpreadCallTest.arraysAreIteratedObservably`), 快速路径要先确认 `Array.prototype[Symbol.iterator]` 与数组迭代器的 `next` 都未被覆写, 改动在上游的数组字面量路径, 登记 Q19 (A 保持现状, 已先行); 维护者 2026-10-26 08:25 改选 B, 由 P6.9 实施 (见 "P6.8 / P6.9").

### 逻辑赋值短路 (P6.7)

- `IRFactory.createAssignment` 开头交给 `LogicalAssignment.lower`, 把 `a op= b` 降为 `a op (a = b)` (op 为 `||` / `&&` / `??`): 读与写都是普通的 IR, 两个后端不改; 写入走 `Parser.simpleAssignment`, 所以 const (只在真正写入时报 TypeError), 严格模式, setter, 私有名的检查与匿名函数的名字推断都照旧.
- 属性引用的对象与非常量键只求值一次: 存进 LETEXPR 的临时绑定 (做法同 `Parser.destructuringAssignmentHelper`, 名字 `%` + `getNextTempName`, 标识符引用不到), NodeTransformer 把它变为局部变量 (无活动对象时) 或作用域对象 (脚本顶层, 含嵌套函数的函数). `this` / `super` / 字符串与数字键 / 私有名重新求值, 不用临时绑定. 非常量键时读之前对基对象做 RequireObjectCoercible (`ClassOp.REQUIRE_OBJECT`): GetValue 先 ToObject 再 ToPropertyKey, Rhino 的元素读取是反过来的 (`null[{toString}] ||= 1` 先报 TypeError, 不转换键). 派生构造器里的 `super[k]` 先读 this (未初始化报 ReferenceError) 再求值键, 加一个 THIS 的临时绑定.
- 调用作为目标 (`f() ||= 1`) 报 `msg.bad.assign.left` (SyntaxError): 逻辑赋值没有 `=` / 复合赋值的 web 兼容例外 (test262 `assignmenttargettype` 2 个文件因此解锁); 可选链目标由 Parser 照旧报错. 特殊属性 (`__proto__` 等的 `GET_REF`) 与 E4X 引用返回 null, 照旧走上游 "总是写回" 的路径 (HOOKS.md 第 8 节).
- 顺带修复 1 (附录 C Q18, 已按推荐先行): P6.7 之后 `logical-assignment` 目录仍有 3 个失败 (`lgcl-{and,or,nullish}-assignment-operator-no-set-put.js`, onlyStrict), 根因不在逻辑赋值: 上游 `AccessorSlot.FunctionSetter` 对显式 `set: undefined` 的访问器写入静默成功, 省略 `set` 时 setter 为 null 才走 `throwNoSetterException`. 钩子 5 行让 target 不是函数的 `FunctionSetter` 按没有 setter 处理 (严格模式 TypeError, 非严格忽略), `=` / 复合赋值同样受益 (`assignment/11.13.1-2-s.js`, `compound-assignment/11.13.2-34..37-s.js`).
- 顺带修复 2: 编译模式的 `super` 原来把当前作用域直接强转为 `NativeCall` 取 home object, 方法里 let 块 (函数有活动对象时 let 块是作用域对象) 或 with 语句中的 `super` 抛 Java `ClassCastException` (上游缺陷, 对象字面量方法同样; 解释器用 `frame.fnOrScript.getHomeObject()` 不受影响), P6.7 的临时绑定 (`super[k] ||= v`) 也会碰到. 改为 `ClassRuntime.homeObject` 沿作用域链找到函数的活动对象 (BodyCodegen 1 行钩子, 删上游 6 行).

### 上游 PR 拆分边界 (P8)

- 实参展开一个 PR: `SpreadCall` / `SpreadCallCodegen` 两个新文件与 IRFactory 2, Icode 6, CodeGenerator 5, Interpreter 5, BodyCodegen 1, OptTransformer 1 行钩子. fork 的 icode 注册与名字经 `ClassInterpreter` (上游没有), PR 里改为在 `Interpreter` 的指令表与 `Icode.bytecodeName` 直接登记; icode 编号接在上游链尾. 测试取 `SpreadCallTest` 中不用 class 的用例 (super 用例改用对象字面量方法), properties 在干净的上游克隆上重生成.
- 逻辑赋值短路一个 PR (可与上面合并, 由 P8 定): `LogicalAssignment` 依赖 fork 的 `ClassOp.REQUIRE_OBJECT` / `ClassOp.THIS` / `ClassLowering.newClassNode` 与私有名 (`ClassParser.isPrivateBinding`), 上游版本去掉私有名与派生构造器分支, RequireObjectCoercible 改用上游已有的运行时检查或一个新 icode; IRFactory 2 行钩子.
- `set: undefined` 与编译模式块内 `super` 各是几行的独立修复, 分别单独 PR (后者的 helper 放进 `ScriptRuntime`, 不依赖 `ClassRuntime`).

### 未结问题

- 附录 C Q18 (`set: undefined` 修复, 已先行) 维护者 2026-10-26 08:25 确认保持现状; Q19 (展开的快速路径) 改选 B, 由 P6.9 实施.
- 编译模式: 内联原型的对象字面量 `{ __proto__: { x: 3 }, m() { return super.x; } }` 里 `super.x` 读到 undefined (原型本身正确, 解释模式正常); 2026-10-20 的 `rhino-all` 旧 jar 同样, 与本阶段无关; 已由 P6.8 修复 (见 "P6.8 / P6.9").
- test262 里与本阶段目录相关但仍登记的: `expressions/call` 的 `tco-*.js` 6 个 (T10 特性 tail-call-optimization) 与 `eval-realm-indirect.js` (跨 realm 间接 eval), `expressions/super/prop-expr-getsuperbase-before-topropertykey-putvalue-increment.js` (解释 / 调试器模式, `super[k]++` 的顺序), 都早于 P6.6 登记, 与展开 / 逻辑赋值无关.
- 编译模式下函数里数字类型的寄存器变量作 callee 并直接返回 (`function t() { var x = 1; return x(2); }`) 报 `VerifyError` (展开与否都一样): 已由 P6.8 修复. 上游既有, 未改: 编译模式普通调用 1000 层递归即 `StackOverflowError`.

### 验证

- 提交: 191c7f2be (P6.6 功能), f2072a5b4 (P6.7 功能与两个顺带修复), e97db5209 (`SpreadCallTest` 15 例, `LogicalAssignmentTest` 12 例, 两模式), fb0c04fc6 (properties), 勾选提交. P6.6 提交单独编译并通过 `HooksRegistryTest` / `ClassChainUniquenessTest` / `SpreadCallTest` / `ClassSyntaxTest`.
- properties 重生成: 解锁 122 (实参展开 84, 短路 23, `set: undefined` 15), 新增失败 0, 标签变化 0 (`build/upstream-sync/class-p6b-20261025/unlocked-by-cause.txt`).
- 五模块全量 (JDK 21, `--rerun-tasks`): 149252 例 27 失败, 对照 P6 新增 0; 门禁全部通过. 上游 `LogicalOrAndAssignmentTest` 与 `ClassSyntaxTest262CoreTest` (含 "已知失败通过时报错") 通过.

## P6.8 / P6.9 编译模式的两个缺陷与数组展开的快速路径 (2026-10-26, 子会话 rhino-p6b)

P6.8 是 P6.6 / P6.7 时发现的两个上游缺陷 (维护者要求修复, 附录 C Q20), P6.9 是附录 C Q19 = B. 都与 class 无关, 是通用修复, 标记沿用 `// AutoJs6: class syntax`; 钩子与新文件见 HOOKS.md 第 3 / 4 节的 P6.8 / P6.9 行.

### P6.8 编译模式的两个上游缺陷

- 嵌套对象字面量与 home object: `BodyCodegen.visitObjectLiteral` 把新对象存进 `savedHomeObjectLocal`, `visitFunction` 的方法定义分支以它作 home object; 字段只有一个, 生成属性值时遇到嵌套的对象字面量 (内联 `__proto__: {...}`, 方法前面任何值为对象字面量的属性) 会被覆盖且不恢复, 其后的方法 / 访问器以内层对象为 home object, `super.x` 读的是内层对象的原型 (通常是 `Object.prototype`). 解释器从栈上取 home object, 不受影响. 修法: 生成属性前保存外层的值, 之后恢复 (2 行钩子). 上游另有一处小问题未改: 这个局部变量每个字面量申请一次, 从不释放.
- 数字值的 callee: `Optimizer.rewriteForNumberVariables` 的 CALL 只改写 callee 的子节点 (`rewriteAsObjectChildren(child, child.getFirstChild())`), callee 本身没经过数字类型改写, 而 `visitGetVar` 对数字变量总是 `DLOAD`, 于是 `y(2)` 以 double 进入 `getValueAndThis` (`VerifyError`); 赋值 / 自增作 callee (`(y = 2)(1)`, `(y++)(1)`) 则因 SETVAR / INC 没被标记而在生成器里断言失败或报 "Bad tree". 修法: callee 本身按对象位置改写 (结果为数字时包 `TO_OBJECT`, 同 `rewriteAsObjectChildren` 对其他子节点的做法), 4 行钩子并删上游 1 行; GETPROP / NAME 等 callee 的改写结果与原来相同, GETELEM 的数字下标沿用 `generateLookupResult` 已有的 `ISNUMBER_PROP` 处理.
- 测试 `CompiledModeFixesTest` 3 个用例两模式通过. 上游 PR: 各是几行的独立修复, 不依赖 fork 其他部分 (`ClassBodyCodegen.toObject` 在 PR 里内联进 `Optimizer`).

### P6.9 数组展开的快速路径

- 入口: 三个后端的数组字面量展开都经 `NewLiteralStorage.spreadArray`, 开头 1 行钩子先试 `ArraySpread.spread`, 协议不可观察时把元素直接复制进字面量的存储 (只扩容一次, 不经 `IteratorLikeIterable` 与结果对象), 否则照旧. 展开调用的实参就是这个数组字面量 (P6.6), 所以 `f(...a)` / `o.m(...a)` / `super.m(...a)` / `new F(...a)` / `super(...a)` 跟着变快. 编译模式只有一个展开实参的调用再省掉数组字面量: `SpreadCallCodegen` 只求值展开的值, `SpreadCall.spreadArgs` 用 `ArraySpread.elements` 得到实参数组, 不行再经 `NewLiteralStorage` 按协议展开 (与数组字面量同一路径, 错误与消息相同, `ArraySpreadTest.evaluationOrderAndErrors`). 解释模式不另开路径: 字面量的开销在 icode 分派上, 计时已是 apply 的 1.1-1.2 倍, 为此加 icode 或操作数不值得.
- 条件, 每条对应上游慢路径里一个可被脚本观察的步骤 (`spreadArray` -> `ScriptRuntime.callIterator` -> `IteratorLikeIterable`): 读 `Symbol.iterator` 并调用, 读 `next` 与 `return`, 每次 `next()` 新建结果对象并用 `putProperty` 写 `value` / `done` (会找到 `Object.prototype` 上的 setter), 读 `done` / `value`, 结束时调 `return`; 数组迭代器 `nextValue` 读自有元素 (访问器元素会调 getter). 因此要求: 来源恰为 `NativeArray`, denseOnly (没有访问器元素), 没有空洞, 没有自身的 `Symbol.iterator`; 原型恰为 `NativeArray`, 自身的 `Symbol.iterator` 是普通数据槽 (`StandardSlot`, 不是访问器 / lambda / 延迟加载槽), 值是内建 `values`; `values` 所在 realm 就是调用者的 realm (迭代器的原型取自函数的声明作用域, 结果对象的原型取自调用处的作用域, 要求两者一致); 该 realm 的 `%ArrayIteratorPrototype%` (顶层关联值 `"ArrayIterator"`) 自身的 `next` 是普通数据槽且为内建, 没有 `return`, 原型是缓存的 `Object.prototype`; `Object.prototype` 没有原型, 没有 `return` / `value` / `done`. 检查只读槽 (`getMap().query`), 不调 getter, 每次展开做一次: 运行中途改了任一项, 下一次展开就走协议, 同一调用的两个展开之间改也一样 (`ArraySpreadTest.changesBetweenSpreadsOfOneCallAreObserved`).
- 认内建函数: 上游的 `NativeArray.ITERATOR_DESCRIPTOR` 按 `Symbol.iterator` 找方法描述符, 而 `Symbol.iterator` 是 `values` 的别名 (`withProp(..., alias("values"))`), 不在方法表里, 所以它是 null; `NativeTypedArrayView` 第 518 行拿它比较的快速路径因此从不生效 (上游既有, 未改). fork 在 NativeArray 加 `VALUES_DESCRIPTOR` (`findProtoDesc("values")`), NativeArrayIterator 加 `NEXT_DESCRIPTOR` (`findCtorDesc("next")`), 各 2 行. 把同一个内建赋回去 (`Array.prototype[Symbol.iterator] = Array.prototype.values`) 不改槽的类型与值, 仍走快速路径 (不可观察).
- 空洞的取舍: 上游迭代器只读自有元素, 空洞得 undefined (规范要求经原型链读, 附录 C Q21); 快速路径本可照抄, 但按维护者的要求空洞走协议, 这样上游日后修正这一点时快速路径不会跟着出错. Array 子类的实例 (`A.of(...)`, `new A(...)`) 在 fork 里建出的不是 denseOnly, 改过原型的数组原型不是数组, 都走协议, 速度同 P6.6.
- 计时 (证据 `build/upstream-sync/class-p6c-20261026/bench-spread3.txt`): 同一构建用临时系统属性关掉快速路径作 "改动前" (提交前已删), 每个形式单独一个进程 (同进程交替时三个形式共享 JIT 状态, 改动后其中一个会随顺序落到约 2 倍, 见证据), 两次运行的中位数, ns/次, a 为 8 个元素:

| 形式 | 解释 改动前 | 解释 改动后 | 编译 改动前 | 编译 改动后 |
|---|---|---|---|---|
| `f(...a)` | 1114 / 1103 | 661 / 588 | 728 / 642 | 53.8 / 53.8 |
| `f.apply(null, a)` | 548 / 528 | 542 / 538 | 53.6 / 58.2 | 58.3 / 53.9 |
| `f(...a)` / apply | 2.03 / 2.09 | 1.22 / 1.09 | 13.6 / 11.0 | 0.92 / 1.00 |
| `[...a]` | 868 / 804 | 260 / 262 | 662 / 671 | 61.9 / 61.8 |
| `o.m(...a)` (对 `o.m.apply`) | 1120 / 1174 (582 / 579) | 614 / 608 (600 / 605) | 628 / 658 (68.7 / 76.4) | 58.0 / 57.3 (78.6 / 67.1) |
| `new F(...a)` (对直接 `new F(a[0], ...)`) | 1323 / 1259 (773 / 854) | 744 / 737 (766 / 784) | 749 / 764 (111 / 122) | 96.6 / 113 (107 / 109) |
| `super.m(...a)` (对 `super.m.apply`) | 1390 / 1478 (644 / 647) | 704 / 719 (645 / 655) | 742 / 769 (93.8 / 84.5) | 101 / 90.7 (105 / 94.4) |
| `f(0, ...a, ...a)` | 1912 / 1860 | 658 / 761 | 1324 / 1228 | 233 / 237 |

  目标 "`f(...a)` 不慢于 `f.apply` 的 1.5 倍" 两种模式都达到 (解释 1.09-1.22, 编译 0.92-1.00). 编译模式多个实参或多个展开时仍建数组字面量 (`f(0, ...a, ...a)` 233 ns), 与 `[...a]` 同速.
- 上游与规范的三处偏差 (附录 C Q21, 实测两模式都在): `Array.prototype[1] = 'p'; [...[1, , 3]]` 得 `1,,3` (规范 `1,p,3`); `%ArrayIteratorPrototype%.return` 存在时正常展开完也调用它 1 次 (`IteratorLikeIterable.close`, 规范不调); `Object.prototype.value` 有 setter 时每个结果对象都调用它 (2 个元素 3 次, 规范用 CreateDataProperty 不调). 快速路径只在它们都不可观察时生效, 所以不改变它们; `ArraySpreadTest.returnAndResultPropertiesAsTheProtocolHasThem` 只要求快慢两路一致, 上游修正后测试照样成立.
- 测试 `ArraySpreadTest` (rhino 模块, 包 `org.mozilla.javascript`, 为了直接调包内的 `ArraySpread.elements`) 13 个用例; JS 用例两模式, 每个场景拿可能走快速路径的数组与 `twin(a)` (同样的元素, 自身 `Symbol.iterator` 设为内建 `values`, 协议行为相同但必走慢路径) 比较七种展开形式的结果与日志.

### P6.10 迭代协议的三处偏差与 Q22 (2026-10-26, 附录 C Q21 = B, 维护者 11:19 拍板)

- 数组迭代器读元素 (Q21 (1)): `NativeArrayIterator.nextValue` 改用 `ScriptableObject.getProperty(arrayLike, index)` (规范 CreateArrayIterator 的 Get), 空洞找到原型链上的索引属性, 访问器以数组为 this. 所有经数组迭代器的地方都受益: 展开, 展开调用, for-of, `Array.from`, `values()` / `entries()`, 参数解构, `yield*`; TypedArray 与字符串在长度内的元素都是自有的, 结果不变. 快速路径的 "没有空洞" 条件因此是必要的 (空洞要读原型).
- 正常结束不关闭 (Q21 (2)) 与 Q22: `IteratorLikeIterable` 原来在构造时就查找 `return` (getter 被调用, 不可调用时立刻 TypeError), `close` 只要有 `return` 就调用, 于是正常结束, 以及 `next()` / 结果的 `done` / `value` 自身抛错 (规范 IteratorStep 的 abrupt, 不关闭) 也都调用. 现在字段 `exhausted` 在 `hasNext` 向迭代器要结果前置位, 读到值后清零: 结果 done 或迭代器自身抛错时保持置位, `close` 不关闭; 使用者在两次 `hasNext` 之间停下 (break, 提前返回, 使用者的异常) 时未置位, `close` 经新文件 `IteratorClose` 查找并调用 `return`. Q22 (查找时机与迭代器自身抛错) 是探测时发现的同一处的另两处偏差, 按推荐先行, 单独提交便于撤回. 不变的: `return` 的结果不检查是否为对象 (同上游); 使用者出错时 `close` 的异常由 try-with-resources 记为 suppressed, 使用者的异常胜出 (规范 IteratorClose 对 throw completion 的处理).
- 结果对象 (Q21 (3)): `ES6Iterator.makeIteratorResult` 用新对象自身的 `put` 写 `value` / `done` (CreateDataProperty), 不再经 `putProperty` 找到 `Object.prototype` 上的 setter 或只读属性. 全部 ES6 迭代器 (数组, 字符串, Map / Set, RegExp String) 与生成器 (`ES6Generator` 在结果上再写值时已是自有属性) 都经这里.
- 逐处核对的调用者 (两模式实测, `IteratorProtocolFixesTest`): `NewLiteralStorage.spreadArray` (展开与展开调用), `NativeArray.js_from`, `BuiltinConstruction.addEntriesFromIterable` / `addValuesFromIterable` (Map / Set / WeakMap / WeakSet 装入, fork P4), `ScriptRuntime.loadFromIterable` (`Object.fromEntries`), `NativeError` (AggregateError), `NativeTypedArrayView` (构造与 `from`), `AbstractEcmaObjectOperations` (`Object.groupBy` / `Map.groupBy`), `NativeSet` 的 6 个集合方法: 都是 try-with-resources, 正常结束不再关闭, 提前停下 (Map 条目不是对象, `Array.from` 的映射函数抛错, `isDisjointFrom` 提前返回) 照旧关闭. `NativePromise` 的 all / allSettled / any / race 原来就按 `Itr.isDone` / `setDone` 只在未完成时关闭, 不变. for-of 与参数解构不经 `IteratorLikeIterable` (fork P2 的 `ClassRuntime.iteratorClose`, 正常结束不关闭, 提前停下关闭并检查结果), 不变. 变量 / 赋值的数组解构在上游按下标读, 根本不走迭代器协议 (登记 Q25).
- 快速路径: 条件不变 (`return` / `value` / `done` 的检查对展开已不可观察, 作为保守条件保留, `ArraySpread` 类注释); `ArraySpreadTest.returnAndResultPropertiesAsTheProtocolHasThem` 改为要求快慢两路都等于普通元素 (原来要求慢路径有日志).
- 新发现未修 (登记待决): Set 的集合方法对 `keys()` 的结果再调 `Symbol.iterator` (规范把它直接当迭代器, 只有 `next` 的迭代器对象报 TypeError, Q23); `Object.fromEntries` 读条目的 `0` / `1` 只看自有属性 (`ScriptRuntime.loadFromIterable` 的 `sVal.get(0, sVal)`, Map 装入走 fork P4 的 `getProperty`, 是对的, Q24); 变量 / let / const / 赋值 / catch 参数 / for 头部的数组解构不走迭代器协议 (`Parser.destructuringArray` 只给函数参数生成迭代器, `var [a, b] = new Set([1, 2])` 得 undefined, test262 登记的数组解构失败约 180 个, Q25).
- 结果: 计时同 P6.9 的方法 (每个形式单独进程, 30 次预热, 31 轮中位数, 两次), `f(...a)` 对 `f.apply(null, a)` 解释 1.07 / 1.10 倍, 编译 1.01 / 0.91 倍, `[...a]` 解释 246 / 247 ns (P6.9 后 260 / 262), 编译 61 / 62 ns (P6.9 后 62 / 62), 快速路径未变, 慢路径的 `getProperty` 对自有元素与 `get` 同价. test262 全部目录三模式各跑一次 (只有三处修正 / 加 Q22): 137526 例失败 0, 意外通过只有 JDK 21 的 39 个 Unicode 用例 (同 P6.9), properties 不重生成; test262 现有用例没有覆盖这几处 (Q22 的两处同样), 所以既无新通过也无新失败.

### P6.11 Set 集合方法与 `Object.fromEntries` (2026-10-26, 附录 C Q23 / Q24 = A, 维护者 12:19 前拍板)

- keys 迭代器 (Q23): `NativeSet` 的 `intersection` / `union` / `difference` / `symmetricDifference` / `isSupersetOf` / `isDisjointFrom` 遍历 `other.keys()` 的 6 处原来对结果再调 `ScriptRuntime.callIterator` (读并调用它的 `Symbol.iterator`). 规范的集合方法用 GetIteratorFromMethod: `keys()` 的结果本身就是迭代器 (不是对象报 TypeError), 再读它的 `next`. 新文件 `SetLikeKeys.iterator` 只做对象检查 (Symbol 也算非对象), 参数同 `callIterator`, 每处只换一个方法名. 遍历仍经 `IteratorLikeIterable` (try-with-resources), 所以提前得出结果 (`isSupersetOf` 遇到不在 this 里的值, `isDisjointFrom` 遇到在 this 里的值) 关闭迭代器, 正常结束不关闭 (P6.10).
- 条目 (Q24): `ScriptRuntime.loadFromIterable` (在 `rhino` 里只被 `Object.fromEntries` 用) 读条目的 `0` / `1` 由 `sVal.get(i, sVal)` 改为 `ScriptableObject.getProperty(sVal, i)`: 空洞找到原型的索引属性, 原型上的 getter 以条目为 this. 先读键再读值, 条目不是对象 / 读取出错时照旧关闭迭代器.
- `built-ins/Set` 的 18 个登记失败逐个归因 (`run262.py` 两模式, 修前修后各跑一次): Q23 解锁 4 个 (`difference/set-like-class-mutation.js`, `intersection/set-like-class-mutation.js`, `isDisjointFrom/set-like-iter-return.js`, `isSupersetOf/set-like-iter-return.js`; 后两个同时依赖 P6.10 的正常结束不关闭). 剩下 14 个与 Q23 无关, 都是 `NativeSet` 的其余偏差 (登记 Q26): GetSetRecord 先读 `size` / `has` / `keys` 三项再 ToNumber (规范先 ToNumber 与范围检查, 再读查 `has`, 再读查 `keys`; `difference` / `intersection` / `isDisjointFrom` / `isSubsetOf` / `isSupersetOf` / `union` 的 `set-like-class-order.js` 6 个); `union` 在 GetSetRecord 之前复制 this (`union/set-like-class-mutation.js`); `isSupersetOf` 在 this 较小时仍遍历 keys (`isSupersetOf/set-like-array.js`); `symmetricDifference` 调用参数的 `has` (该目录 6 个).
- 新发现未修 (登记 Q27): `Reflect.get` / `Reflect.has` 的数组下标字符串键不按下标查找 (`NativeReflect.get` 对非 Number 的键用 `getSuperProperty(target, receiver, String)`, 下标属性存在数组的稠密存储或按 int 键的槽里, 名字查不到), Proxy 的 get trap 用 `Reflect.get(t, k, r)` 转发时下标全部是 undefined; `Reflect.get` 读不到时返回 `Undefined.SCRIPTABLE_UNDEFINED`, `typeof` 得 "object". `SetMethodsAndFromEntriesTest` 的 Proxy 用例因此在 trap 里用 `t[k]`.
- 结果: properties 用 JDK 17 重生成 (全部目录三模式), 解锁 4 个 (都是上面 Q23 的 4 个), 新增失败 0, 标签变化 0; `built-ins/Object/fromEntries` 原本就没有登记失败, 修后 25 个文件两模式仍通过 (test262 没有经原型链读条目的用例, Q24 由 `SetMethodsAndFromEntriesTest` 覆盖).

### P6.12 参数之外的数组解构走迭代器协议 (2026-10-26, 附录 C Q25 = A, 维护者 12:19 前拍板)

- 原状: 只有函数参数的数组解构 (ES6 起) 走迭代器协议; var / let / const / 赋值 / catch 参数 (`IRFactory.transformTry` 把它改写成 catch 体开头的 let 语句) / for 头部都由 `Parser.destructuringArray` 降为 `tmp[i]` 与 `tmp.slice(i)`, Set / Map / 生成器等非数组的可迭代对象得 undefined, 不可迭代的值也不报错.
- 记录与步骤: 每个参数之外的数组模式在 `BindingLowering.open` 里得到一个 LOCAL_BLOCK, 它的局部变量存迭代器记录 (`ArrayDestructuring.IteratorRecord`); 模式的各步是 `ClassOp.DESTRUCTURE` 节点 (一个 icode `CLASS_DESTRUCTURE` 加步骤字节, 编译模式调 `ArrayDestructuring.destructure`): OPEN (GetIterator, 只读一次 `next`), STEP (IteratorStepValue, 完成后不再调 `next`; `next` / `done` / `value` 出错时记录已标记完成, 不关闭), SKIP (空位, 不读 `value`), REST, VALUE (带默认值的元素读两次值, STEP 单独成一个表达式, 两处读 VALUE), FINISH (未完成时 IteratorClose, `return` 的结果须是对象). 嵌套模式各有记录, 由内向外.
- 中途出错的关闭: 步骤是表达式, try 只能放在语句上, 所以 IRFactory.transform 开头的钩子把可能含模式的语句 (表达式语句, 声明, return, throw, if, switch, with, while / do / for / for-in / for-of; for 头部的声明归循环) 作为 "所在语句" 变换, 模式登记到同一函数里最内层的所在语句; 变换后每个记录包一层 `try { 语句 } catch { CLOSE_QUIET; rethrow }`, 内层模式在内. CLOSE_QUIET 忽略 `return` 的错误 (原异常优先); 生成器里语句含 yield 时再加 `finally { CLOSE_RETURN }` (生成器在模式中的 yield 处被 `return()`). 记录完成后这些步骤什么也不做. for-in / for-of 头部每次迭代的解构是自己的所在语句 (`createForIn` 的钩子), 先于 fork P2 的循环关闭. 不在其函数的语句里的模式 (参数默认值里的解构赋值, 1.7 的推导) 仍按下标读.
- 不建 catch 作用域: 第一版用 `createTryCatchFinally` 的 catch, 它要求 activation (catch 作用域是 with 作用域), 整个函数的变量都进了作用域对象: 编译模式 `var [x, y] = a` 的循环从 11 ns 变成 146 ns. 改为 `BindingLowering.closing` 直接建 TRY 节点 (处理器只关闭并 RETHROW, 不绑定异常), 变量照旧在寄存器 / 栈里. fork P2 的 for-of 关闭原来同样用 `createTryCatchFinally`, 含 for-of 的函数整个进入 activation (同函数里无关的循环解释模式 2.2 倍, 编译模式 12 倍), 一并改用 `closing` (附录 C Q31, 已按推荐先行), `createTryCatchFinally` 恢复为上游的 private.
- 普通数组: `ArraySpread.iterationRealm` (从 P6.9 的条件里拆出: 无自身 `Symbol.iterator`, 原型是数组且其 `Symbol.iterator` 是内建 `values`, 该 realm 的内建 `next`) 成立时不建迭代器, 按数组迭代器的方式读 (每步对照当时的长度, `ScriptableObject.getProperty` 读元素, 空位也读, 同 P6.10 的 `nextValue`); FINISH 时 `%ArrayIteratorPrototype%` / `Object.prototype` 上有 `return` (`mayHaveReturn`) 才在已读到的位置建出数组迭代器 (`NativeArrayIterator.setIndex`) 再关闭. 不要求密集或无空洞 (与展开不同, 解构不复制).
- 守卫: 每次解构都查一遍 (约 5 次槽表查找) 时编译模式仍是 44 ns. `ArrayIterationGuard` 在某 realm 首次确认成立后, 把 `Array.prototype` / `%ArrayIteratorPrototype%` / `Object.prototype` 的槽表换成 `Watched` 子类 (槽的副本, 旧表的读者不受影响), 新建 / 重定义 / 删除 `Symbol.iterator` / `next` / `return` 或表扩容 (`promoteMap`) 时作废; 已有属性的普通写入原地改槽的值, 由 `holds` 比较两个槽的值, 另比较两个槽表与两个原型. 作废后不恢复, 该 realm 回到每次查找. 线程安全的槽表不换 (只认 `EmbeddedSlotMap` / `ImmutableSmallSlotMap`).
- 计时 (`bench-dstr-p612.txt`, `bench-dstr.js` 十种形式, 两次取中位数的中位, 修前是 P6.11 的下标读): 解释模式 varDecl 228 -> 287 ns (1.26 倍), let 1.18, const 1.25, 赋值 1.16, 交换 1.27, 四元素 1.16, rest 0.85, 默认值 1.38, for-of 头部 1.06; 编译模式 varDecl 11.2 -> 23.6 ns (2.1 倍), let 1.8, const 1.3, 赋值 1.8, 交换 1.5, 四元素 2.1, rest 0.65, 默认值 1.7, for-of 头部 1.06. 1.1 倍的要求只在 for-of 头部与 rest 达到: 修前的下标读不调用任何运行时方法 (编译模式两次 GETELEM 约 2 ns), 修后每个模式至少 OPEN + 每元素一步 + FINISH 的调用与一个记录对象; 解释模式多出的是 4 次指令分派 (加下标寄存器前缀) 与记录. 再往下需要编译模式内联快速路径 (按守卫分支到下标读) 或简单模式的合并指令, 登记附录 C Q28.
- 兼容性: 不可迭代的类数组对象 (`{0: 1, length: 1}`, 没有 `Symbol.iterator` 的宿主对象) 原来能按下标解构, 现在报 TypeError (规范行为, Chrome 同样); Java 数组与 `java.util.List` 可迭代, 不受影响. 宿主 API 返回的集合是否都可迭代留给 P7 核对, 登记附录 C Q29. 消息同展开与参数解构 ("Cannot find function Symbol(Symbol.iterator).").
- 新发现未修: 默认值在目标已有值时不生效 (`processDestructuringDefaults` 生成 `x = (x === undefined) ? (v === undefined ? d : v) : x`, 赋值模式与循环里重复执行的 var 声明可见; 数组与对象模式都有, 上游既有), 登记附录 C Q30; 赋值模式的成员表达式目标先取值后求引用 (上游顺序, P6.12 之后关闭时机可观察, 登记附录 C Q32).
- V2: 没有 IR 到 V2 的编译器 (附录 C Q11), 同 P6.6 不加 V2 指令类.

### 上游 PR 拆分边界 (P8)

- P6.8 的两个修复各是几行的独立 PR (同上 "P6.8"): 不依赖 fork 其他部分, `ClassBodyCodegen.toObject` 在 PR 里内联进 `Optimizer`, `savedHomeObjectLocal` 的保存 / 恢复原样.
- P6.9 一个 PR 候选, 快速路径是否值得上游由评审定 (附录 C 与 P8 附记): `ArraySpread` 加 `NewLiteralStorage.spreadArray` 的 1 行调用即可单独成立 (只加速 `[...a]`, 上游没有展开调用); PR 里把 `NativeArray.ITERATOR_DESCRIPTOR` 改为取 `values` 的描述符 (顺带修好 `NativeTypedArrayView` 的比较), 不加 `VALUES_DESCRIPTOR`, `NEXT_DESCRIPTOR` 照加. 编译模式单个展开实参的路径 (`SpreadCall.singleSpread` / `spreadArgs`, `SpreadCallCodegen` 的分支) 依赖 P6.6 的实参展开, 随 P6.6 的 PR 或排在它之后.
- P6.10 一个 PR 候选 (规范修正, 可与 P6.9 合为一个 PR 由评审定): 新文件 `IteratorClose` 加 7 行钩子 (NativeArrayIterator 1, ES6Iterator 2, IteratorLikeIterable 4), 不依赖 fork 其他部分; Q22 是单独一个提交, PR 里可与 Q21 的三处合在一起. 测试 `IteratorProtocolFixesTest` 里 Map / Set 装入的用例在上游走 `NativeMap` / `NativeSet` 自己的 `loadFromIterable` (fork P4 换成了 `BuiltinConstruction`), PR 里在上游版本上重跑核对; 参数解构与 for-of 的用例依赖 fork P2 的迭代器关闭, PR 里去掉或改为只核对上游已有的部分.
- P6.11 一个 PR 候选: 新文件 `SetLikeKeys` 加 8 行钩子 (NativeSet 6, ScriptRuntime 2), 不依赖 fork 其他部分; 测试里正常结束不关闭的断言依赖 P6.10, 随 P6.10 的 PR 或排在它之后.
- P6.12 一个 PR 候选 (规范修正, 见 ROADMAP P8 附记): 依赖 P6.10 (数组迭代器按 Get 读元素); 上游没有 `Token.CLASS` / `ClassOp`, PR 里改为自己的 IR 节点与 icode, `BindingLowering` 的所在语句与 `closing` 搬进 IRFactory 或一个新文件; 测试 `ArrayDestructuringTest` 里 for-of 头部关闭顺序的用例依赖 fork P2 的 for-of 关闭, PR 里去掉或随它的 PR. `ArrayIterationGuard` 换内建原型的槽表, 评审可能不接受, 可以拆成第二个提交 (不带它时只是慢, 语义相同).
- 要替换的 fork 依赖: 没有 `ClassRuntime` / `ClassOp` 依赖; `ArraySpread` 用到的包内成员 (`SlotMapOwner.getMap()`, `Slot.value`, `NativeArray.getDenseOnly()`, `TopLevel.getBuiltinPrototype(Builtins)` 的缓存) 都是上游已有, 同包可用; 测试 `ArraySpreadTest` 去掉 `super.m(...)` / `class` 形式 (上游没有 class 与展开调用) 后可用于 `[...a]`, 展开调用的部分随 P6.6 的 PR.

### 未结问题 (P6.8-P6.12)

- 附录 C Q21 (上游展开的三处规范偏差): 维护者选 B, 已由 P6.10 修正 (见上); Q22-Q25 已决 A (Q22 随 P6.10, Q23 / Q24 为 P6.11, Q25 为 P6.12); P6.11 新登记 Q26 (Set 集合方法的其余偏差) / Q27 (Reflect 的下标字符串键与 undefined); P6.12 新登记 Q28 (计时门槛只部分达到, 推荐接受现状), Q29 (不可迭代的类数组对象现在报 TypeError, P7 核对宿主集合), Q30 (默认值在目标已有值时不生效, 上游缺陷, 推荐 fork 修), Q31 (for-of 关闭不再要求 activation, 已按推荐先行), Q32 (数组赋值模式的成员目标先取值后求引用, 推荐 fork 修); 都不阻塞 P7.
- 未改的上游既有问题: `NativeTypedArrayView` 拿 null 的 `ITERATOR_DESCRIPTOR` 比较 (TypedArray 由数组构造的快速路径从不生效); fork 的 Array 子类实例不是 denseOnly (只影响速度).

### 验证 (P6.8-P6.12)

- P6.8: 提交 bd10a3967 (功能与 HOOKS.md), a55fc4569 (`CompiledModeFixesTest`), 0fe03a84a (勾选); 五模块全量 149255 例 27 失败, 对照 P6.6 / P6.7 新增 0; test262 无状态变化, properties 不重生成.
- P6.9: 提交 25a1ee39c (功能与 HOOKS.md), 1720a82a2 (`ArraySpreadTest` 13 例), bee17163c (勾选); test262 限定集 (`expressions/call` / `new` / `array` / `super` / `object` / `class`, `statements/class` / `for-of`, `arguments-object`, `built-ins/Array` / `ArrayIteratorPrototype` / `Function`, 三模式 44180 例) 失败 0, 没有 "marked as failing but it does not", 行为不变, properties 不重生成; 五模块全量 (JDK 21, `--rerun-tasks`, 18 分 24 秒, 同时跑 `spotlessCheck`): 149268 例 27 失败 (多出的 13 例是 `ArraySpreadTest`), 失败清单与 P6.8 的 `current-failures-p68.txt` 逐条相同 (只差对象哈希), 新增 0. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `build/upstream-sync/class-p6c-20261026/` (计时脚本与结果, 限定集 properties 与日志, 全量日志与失败清单).
- P6.10: 提交 b61131887 (三处修正与 HOOKS.md, `ArraySpreadTest` 一处断言), c01b234a5 (Q22, `IteratorClose`), 1f8f99066 (`IteratorProtocolFixesTest` 6 例), 勾选提交; 中间提交 b61131887 上跑过 classsyntax 全部与 `ArraySpreadTest` (只有尚未提交的 `IteratorProtocolFixesTest` 里依赖 Q22 的 3 例失败); test262 全部目录三模式 137526 例失败 0, 没有新通过, properties 不重生成; 五模块全量: (JDK 21, `--rerun-tasks`, 18 分 45 秒, 同时跑 `spotlessCheck`) 149274 例 27 失败 (多出的 6 例是 `IteratorProtocolFixesTest`), 失败清单与 P6.9 的 `current-failures.txt` 逐条相同 (只差对象哈希), 新增 0. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `t262-p610.log` / `t262-q22.log` 与两份意外通过清单, `bench-spread3.txt` 末段, `full-tests-p610.log`, `current-failures-p610.txt`.
- P6.11: 提交 4fa5ced86 (功能与 HOOKS.md), 0a67bfc4b (`SetMethodsAndFromEntriesTest` 6 例), 01659e89e (properties: 解锁 4, 新增失败 0), 勾选提交; 五模块全量 (17 分 47 秒) 149280 例 27 失败, 与 P6.10 逐条相同, 新增 0. 门禁通过. 证据 `regen-p611.log`, `props-before-p611.properties`, `full-tests-p611.log`, `current-failures-p611.txt`.
- P6.12: 提交 24e56725a (功能与 HOOKS.md), e94fedb6b (`ArrayDestructuringTest` 14 例), 71326b360 (properties: 解锁 258, 新增失败 0, 标签变化 0), 勾选提交; 五模块全量 (19 分 55 秒) 149294 例 27 失败, 与 P6.11 逐条相同, 新增 0. 门禁通过. 证据 `bench-dstr-p612.txt`, `regen-p612.log`, `props-before-p612.properties`, `pd612/`, `full-tests-p612.log`, `current-failures-p612.txt`.

## P6.13 Set 集合方法, Reflect 的键, 解构默认值, 数组赋值模式的成员目标 (2026-10-26, 附录 C Q26 / Q27 / Q30 / Q32 = A, 维护者 15:3x 拍板)

- Q28 的结论 (维护者选 A, 接受现状): P6.12 之后参数之外的数组解构在解释模式每个模式多 40-90 ns (宿主用解释模式), 编译模式 1.3-2.1 倍; 换来规范行为 (迭代器协议, 提前退出与出错时关闭) 与 test262 的 258 个解锁. 不做简单模式的合并指令, 也不做编译模式的内联快速路径.
- Q29 (维护者选 A): 保持规范行为, 不可迭代的类数组对象解构报 TypeError; 宿主 API 返回的集合是否可迭代由 P7 核对. Q31 (维护者选 A): 保持现状.
- Set (Q26): 新文件 `SetRecord` 按规范读 GetSetRecord: `size` 读后立即 ToNumber (NaN 报 TypeError), ToIntegerOrInfinity, 负数报 RangeError, 再读并检查 `has`, 再读并检查 `keys`; 7 个方法读三项的 3 行换成它, 上游其后的转换与检查保留 (总能通过, 少改上游行). `union` / `symmetricDifference` 的复制挪到 `IteratorLikeIterable` 建好之后 (GetIteratorFromMethod 已调 `keys()` 并读 `next`, 所以 `keys()` 里对 this 的修改可见, `next()` 里的不可见); `symmetricDifference` 按规范只用 keys: this 里有的值从结果删除 (-0 先换成 +0), 都没有的才加入; `isSupersetOf` 在 this 的元素数小于 `size` 时直接 false. `run262.py` 两模式跑 `built-ins/Set` 全部 383 个文件: 只有需要 `$262.createRealm` 的 `proto-from-ctor-realm.js` 在 shell 里跑不了 (套件里通过), 其余全过, 原登记的 14 个都通过.
- Reflect (Q27): 新文件 `ReflectKey`: `of` 是 ToPropertyKey (对象按字符串提示 ToPrimitive 一次, 可得 Symbol; 缺省为 "undefined"), `get` / `has` / `delete` 经 `toStringIdOrIndex` 分派到下标或名字 (上游只按名字查: `Reflect.get(['d'], '0')` 是 undefined, `Reflect.deleteProperty(o, '0')` 返回 true 却不删), `get` 与 `getOwnPropertyDescriptor` 读不到返回 `Undefined.instance` (上游的 `SCRIPTABLE_UNDEFINED` 的 `typeof` 是 "object"). 核对时另发现两处一并改: `defineProperty` 先 ToPropertyDescriptor 再转换键, 且键的异常被 `catch (EcmaError)` 变成 false (test262 `defineProperty/return-abrupt-from-property-key.js`), 改为 checkTarget 与键的转换挪到缺参检查之前 (只传两个实参时规范先转换键, 再在 ToPropertyDescriptor(undefined) 报 TypeError), 且放在 try 之外; `deleteProperty` 经上游 `ScriptableObject.deleteProperty` 删原型链上持有属性的对象 (`Reflect.deleteProperty(Object.create(p), 'a')` 删掉 `p.a`), 也只在属性存在时才调 Proxy 的 deleteProperty trap (trap 抛错传不出来, test262 `deleteProperty/return-abrupt-from-result.js`), 改为总调用目标自身的 [[Delete]] 再看它是否还有该属性. 第一次全量重生成发现 TypedArray 的 `internals/HasProperty` 4 个文件新增失败: TypedArray 是整数索引的奇异对象, 下标键的 [[HasProperty]] 只看下标是否有效, 不查原型链; 按下标分派后 `ScriptableObject.hasProperty(obj, int)` 沿原型链找到了 `TypedArray.prototype[42]` (上游按名字查, 碰巧是 false), 改为 TypedArray 目标的下标键只问它自己 (提交 51d754ac1), 第二次重生成核对. `set` 原来就按 `toStringIdOrIndex` 分派, 未改.
- 新发现未修 (登记 Q33): Proxy 的 set trap 照例以 receiver 转发 (`set(t, k, v, r) { return Reflect.set(t, k, v, r); }`) 时栈溢出, 普通对象与数组的 Proxy 都是; `Reflect.set` 在 receiver 不是 target 时走 `AbstractEcmaObjectOperations.ordinarySet`, 它对 receiver (Proxy) 调 [[Set]] 而不是规范的 [[DefineOwnProperty]], 又回到 set trap. 宿主现在的 jar (2026-10-24) 同样, 与 P6.13 无关. `ReflectKeyTest` 的 Proxy 用例因此只用 get / has trap.
- 解构默认值 (Q30): 外层 `x === undefined ? ... : x` 来自上游默认参数的提交 9ca146955 (设计注释写的是参数: `if (x == undefined) if ($1[0] == undefined) var x = 1; ...`); 参数绑定在每次调用时本来就是 undefined, 判断对参数没有作用, 所以全部路径都去掉, 不分参数与非参数 (嵌套模式的默认值本来就没有外层判断). `DefaultParametersTest` 与 test262 的函数参数 dstr 目录核对不变 (见验证).
- 数组赋值模式的成员目标 (Q32): `BindingLowering.member` (Parser 6 行钩子) 在赋值模式有记录时接管成员表达式目标 (`[o.x]`, `[o[k]]`, `[...o[k]]`, `[o.x = d]`): 变换目标得到 GETPROP / GETELEM, 对象与非常量键存进 let 临时绑定 (沿用 P6.7 的 `LogicalAssignment.Temps`, 改为包内可见), 绑定的初始化先于 STEP / REST, 然后写入; 带默认值时 STEP 单独成一项, 值是 `VALUE === undefined ? d : VALUE`. 求引用时抛错或在键里的 yield 处 `return()` 由 P6.12 的所在语句关闭迭代器. 上游对带默认值的成员目标 (`[o.x = 1] = it`) 直接报 SyntaxError (`processDestructuringDefaults` 只接受名字与嵌套模式), 现在可用. 私有名键是常量 (不建临时绑定), `super.x` / `super[k]` 的 `super` 不存临时绑定, 写入时求值 (键照常先求). 声明 (`var [o.x]`) 照旧报错, 参数与不在语句里的模式不经这里.
- test262: properties 用 JDK 17 重生成 (全部目录三模式, 15 分 16 秒), 失败登记 20029 -> 19968 个文件 (P6 的 `propdiff.py` 计数, 不含整目录排除), 解锁 61, 新增失败 0, 标签变化 0: Q26 14 (`built-ins/Set` 原登记的 14 个全部解锁, 该目录不再有登记), Q27 5 (`Reflect/defineProperty/return-abrupt-from-property-key.js`, `Reflect/deleteProperty/return-abrupt-from-result.js`, `Proxy/deleteProperty/targetdesc-is-configurable-target-is-not-extensible.js`, TypedArray `internals/HasProperty/abrupt-from-ordinary-has-parent-hasproperty.js` 两个), Q30 5 (`array-elem-init-evaluation.js` 与 `array-elem-init-simple-no-strict.js` 在 `expressions/assignment/dstr` 与 `statements/for-of/dstr` 各一, `obj-id-init-simple-no-strict.js`), Q32 37 (两个 dstr 目录各 18: `array-elem-iter-*-close*`, `array-elem-trlg-iter-*-close*`, `array-rest-iter-*-close*`, `array-rest-lref-err.js`, `array-elem-put-obj-literal-prop-ref-init*.js`; 加 `expressions/assignment/destructuring/iterator-destructuring-property-reference-target-evaluation-order.js`). 比预计的约 28 多, 因为带默认值的成员目标原来是 SyntaxError. 证据 `regen-p613.log`, `props-before-p613.properties`, `pd613/`.
- `built-ins/Reflect` 剩 8 个登记失败都不属于 P6.13 的键: `set/*` 6 个 (receiver 与不可写属性, 与 Q33 同源的 OrdinarySet), `deleteProperty/return-boolean.js` strict (严格模式删不可配置属性抛错), `ownKeys/return-on-corresponding-order-large-index.js` (大下标的键序).
- 全量第一次 (149313 例) 比 P6.12 多 4 个失败, 都在上游的 `es2025.SetMethodsTest`: 它断言参数缺 `size` 时的文案 "Set-like object must have a 'size' property", `SetRecord` 把缺失当 undefined 报成了 "size is not a number". 规范只要求 TypeError, 改为缺失时沿用上游的三条文案 (`size` / `has` / `keys`, e16b3d70e), `SetMethodsTest` 31 个全过, 再跑全量 (见验证).
- 计时 (`bench-dstr-p613.txt`, P6.12 的 `bench-dstr.js` 十种形式各两次, 对照 P6.12 的最终值 after3): 解释模式 varDecl 277 / 275 ns (P6.12 298 / 277), let / const / 赋值 / 交换 / 四元素在 -10% 到 +3% 之间, rest 395 / 406 (381 / 374), 手写下标读 217 / 220 (209 / 212, 机器整体慢约 3%); 编译模式各形式在两次之间的波动范围内 (varDecl 19.6 / 33.0, P6.12 27.7 / 19.4). 没有退化; `defaults` 解释模式 346 / 344 (330 / 325) 慢 5% 是 Q30 的正确行为: 上游的外层判断在循环第二次起目标已有值, 跳过了默认值的求值. for-of 头部两模式都比 P6.12 记录的快 (解释 1318 / 2364 ns, 编译 347 / 953 ns), P6.13 没有改这条路径, 原因未查, 以后以本次为准.
- 上游 PR (P8): 四项各是单独的 PR 候选: Q26 `SetRecord` 加 `NativeSet` 33 行, 测试依赖 P6.11 的 `SetLikeKeys` (随它或排在它之后); Q27 `ReflectKey` 加 `NativeReflect` 10 行, 不依赖 fork 其他部分, `ReflectKeyTest` 可原样用; Q30 是 `Parser` 2 行, `DestructuringDefaultsTest` 的参数用例在上游同样成立, 赋值模式与 for-of 头部的用例依赖 P6.12 的迭代器路径 (上游按下标读, 默认值的行为相同); Q32 依赖 P6.12 的迭代器记录 (`BindingLowering.member`, Parser 6 行, 临时绑定沿用 P6.7 的 `LogicalAssignment.Temps`), 随 P6.12 的 PR 或排在它之后, PR 里把 `member` 与 `Temps` 搬进 IRFactory 或新文件.
- 未结: Q26 / Q27 / Q30 / Q32 已决并实施, Q28 / Q29 / Q31 已决 (见上); 新登记 Q33 (Proxy 的 set trap 以 receiver 转发时栈溢出, 上游既有, 推荐 fork 修, 不阻塞 P7). 同在 Proxy 的既有问题 (`Reflect.deleteProperty` 对 Proxy 的结果取自 `has` trap, 严格模式删不可配置属性抛错) 记在 HOOKS.md 第 8 节, 归 Q33 一并处理.
- 验证: 提交 42b618140 / e16b3d70e (Q26), 9e9963ebb (`SetRecordTest` 5 例), 9fa2ef97d / 51d754ac1 (Q27), 960bc4369 (`ReflectKeyTest` 6 例), d8b1d2516 (Q30 / Q32), aac7681e0 (`DestructuringDefaultsTest` 3 例, `ArrayMemberTargetsTest` 5 例), d4d75a5b8 (properties: 解锁 61, 新增失败 0, 标签变化 0), 勾选提交; 五模块全量 (JDK 21, `--rerun-tasks`, 16 分 57 秒, 含 `spotlessCheck`) 149313 例 27 失败, 与 P6.12 的 `current-failures-p612.txt` 逐条相同, 新增 0. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `regen-p613.log`, `props-before-p613.properties`, `pd613/`, `full-tests-p613.log`, `current-failures-p613.txt`, `bench-dstr-p613.txt`.

## P6.14 Proxy 的 [[Set]] / [[Delete]] (2026-10-29, 附录 C Q33 = A, 维护者 13:48 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): Rhino 的 `put` / `delete` 没有返回值, [[Set]] / [[Delete]] 的结果丢了. `Reflect.set` 总返回 true; receiver 与目标相同时直接 `target.put` (不看原型链, 原型上的 setter 不被调用), 不同时走 `AbstractEcmaObjectOperations.ordinarySet`, 它在目标没有该属性时调原型的 `put(key, receiver, v)`, `ScriptableObject.put` 在自身也没有时转给 `receiver.put`, receiver 是 Proxy 就是它的 [[Set]], set trap 以 `Reflect.set(t, k, v, r)` 转发时无限递归 (StackOverflowError, 复现脚本 `rhino-p6b-q33-repro.js` 修前两模式都是, 证据 `q33-repro-before.txt` / `q33-repro-after.txt`); 非对象的 receiver 报错. 没有 set trap 的 Proxy 把 receiver 换成目标 (`start = target`), 目标的 getOwnPropertyDescriptor / defineProperty trap 不被调用, setter 的 this 是目标. 赋值 (`ScriptableObject.putProperty`) 沿原型链问 `has`, 遇到 Proxy 时问它的 has trap, 回答 false 就越过它在 heir 上新建属性, 不调它的 set trap. `Reflect.deleteProperty` 与 `delete p.k` 的结果取自其后 has trap 的回答; 严格模式代码里 `Reflect.deleteProperty` 删不可配置属性抛 TypeError (删除时按调用者的严格模式判断).
- [[Set]] (`OrdinarySet.set`, 规范 10.1.9 OrdinarySet / OrdinarySetWithOwnDescriptor 与 10.5.9): 沿原型链取自有描述符 (`ScriptableObject.getOwnPropertyDescriptor`), 遇到 Proxy 把 receiver 交给它的 [[Set]] 并返回其结果 (trap 结果为 true 时的不变量检查用 SameValue, 上游的 `Objects.equals` 把编译模式的 Double 1.0 与 Integer 1 当成不同). 访问器: 没有 setter 返回 false, 有则在持有它的对象上 put (槽以 receiver 为 setter 的 this, 与上游赋值经原型的路径相同), receiver 不是对象时直接调 setter. 数据属性: 不可写返回 false, receiver 不是对象返回 false; receiver 是 Proxy 时调它的 getOwnPropertyDescriptor (trap), 已有访问器或不可写返回 false, 已有可写的以 `{ value }` 调 defineProperty trap, 没有则以完整的数据描述符 (CreateDataProperty); 没有 defineProperty trap 的 Proxy 一层层交给目标, 目标上不可扩展 / 不可配置时返回 false, 否则以 put 写入 (稠密数组, `length`, Java 实现的槽照旧, 不经 `defineOwnProperty`: `NativeArray.defineOwnProperty` 会把稠密数组拆成槽). receiver 不是 Proxy 时先查它自身已有的访问器 / 不可写属性与可扩展性 (返回 false), 再按上游的方式 put (原型上持有该属性的对象 put 给 receiver, 或 receiver 自己 put), 这样 `Reflect.set(o, k, v)` 与 `o[k] = v` 写入的方式相同. TypedArray 的下标键按整数索引的奇异对象: receiver 是它自己时写元素并返回 true, 无效下标返回 true, 其余以元素为可写数据属性继续. 非 `ScriptableObject` 的 `Scriptable` 在链上时按 has / put 照旧.
- 赋值的原型链查找 (`OrdinarySet.base`, `putProperty` 三个重载的钩子): 与 `getBase` 相同, 只多一条遇到 Proxy 即停, 交给它的 put (`OrdinarySet.put`: [[Set]] 以原对象为 receiver; 严格模式下 false 报 TypeError, 附录 C Q35). `hasProperty` 仍用 `getBase` (`in` 的偏差另登记 Q34). 没有 Proxy 时多一次 `instanceof`, 计时见下.
- [[Delete]] (`OrdinaryDelete`, 10.5.10): Proxy 没有 trap 时交给目标, trap 结果为 false 返回 false, 为 true 时目标的不可配置属性或不可扩展目标报 TypeError; 其他对象只删自身属性, 不可配置的直接返回 false (不进上游的 `checkSlotRemoval`, 所以严格模式代码里的 `Reflect.deleteProperty` 不抛), 其余照 P6.13 调 [[Delete]] 后看是否还有. `delete` 运算符 (`ScriptRuntime.deleteObjectElem`) 只在目标是 Proxy 时交给它 (严格模式下 false 报 TypeError), 普通对象照旧 (严格模式删不可配置属性仍由 `checkSlotRemoval` 报错). P6.13 的 `ReflectKey.delete` 移到这里.
- 顺带: `NativeProxy.getOwnPropertyDescriptor` 在 trap 返回 undefined 且目标没有该属性时空指针 (上游用 `Undefined.isUndefined(targetDesc)` 判断一个 Java null), P6.14 之后每次经转发 Proxy 新建属性都会走到 (`set/trap-is-missing-receiver-multiple-calls*.js`), 改为 `targetDesc == null` (1 行钩子).
- 重生成 test262 时补的两处 (第一次重生成: 新增失败 1, 标签变化 2, 都由上面的赋值查找引出): (1) 以原始值为 base 的赋值 (`OrdinarySet.primitive`, `ScriptRuntime.setObjectProp` / `setObjectElem` / `setObjectIndex` 各 3 行钩子): 按 PutValue 的 `ToObject(base).[[Set]](k, v, base)`, 严格模式下 false 报上游的 `undefWriteError` (消息不变). 上游在严格模式下对一切原始值的 base 先报错 (ES5), 原型上的 setter / Proxy 不被调用; 非严格模式写在临时的包装对象上, setter 的 this 是包装对象. `language/types/reference/put-value-prop-base-primitive.js` 与 `-realm.js` 的非严格模式因赋值查找遇到 Proxy 即停而先通过 (标签 all 变 strict), 补上后两种模式都通过. 只用于字符串, 数字 (含 BigInt), 布尔, Symbol 且语言版本 ES6 起 (Symbol 的原始值 `SymbolKey` 不是 `Scriptable`; 严格模式下 false 时上游的 `undefWriteError` 无法把它转成字符串, 报的是 "The object is not a string", 改报已有的 `msg.no.assign.symbol.strict`; 第二次重生成时这两个用例的严格模式仍因 Symbol 失败, 由此补上); 属性名形式的自增自减 (`'s'.x++`, `propIncrDecr`) 不经这三个入口, 照旧. 同时修了 `OrdinarySet.set` 里 receiver 是原始值时直接调 setter 的一处: Java 实现的 setter (`LambdaAccessorSlot` 的 `LambdaFunction`, 如 `__proto__`) 把 this 强转为 `Scriptable`, `Reflect.set(Object.prototype, '__proto__', {}, 5)` 抛 ClassCastException (第二个功能提交引入, 未发布), 改为传包装对象. (2) `Array.prototype.copyWithin` 的通用循环 (`NativeArray` 2 行, 改动的上游行, `OrdinarySet.getIfPresent`): 先 HasProperty 再 Get, 只有不存在时删除目标下标. 上游用 Get 的结果判断, 把值为 undefined 的源下标也当作不存在 (删除目标), Proxy 的 has trap 只经赋值的 `getBase` 被问到 (问的是目标下标), P6.14 之后赋值不再问 has trap, `built-ins/Array/prototype/copyWithin/return-abrupt-from-has-start.js` 变为失败; 补上后它照常通过, has trap 问的是源下标 (规范).
- 全量测试时补的一处: 上游 `NativeProxyTest.setTrapWithProxyAsReceiverViaWith` 检查 `with (proxy) { p = 1 }` 的 trap 顺序 `has, has, set, getOwnPropertyDescriptor, defineProperty`, 第二个 has 是 SetMutableBinding 的 HasProperty (规范), 上游经 `WithScope.put` 到 `putProperty` 的原型链查找问到; P6.14 之后少了它 (全量 28 失败, 比 P6.13 多这 1 个). `WithScope.put(String)` (with 语句的 VarScope) 加 1 行钩子 (`OrdinarySet.binding`: `with` 对象是 Proxy 时先问它的 has trap), 其他对象不问 (结果不可观察, 不多一次查找). `with (heir)` 而 heir 的原型是 Proxy 时经 `base` 调 set trap, 但 SetMutableBinding 的 HasProperty 不再走到 Proxy 的 has trap (`binding` 只看 `with` 对象本身), 与 `with` 名字查找的其余偏差同属 Q34 (6).
- 行为变化 (宿主脚本可见, 都是规范行为): 严格代码里 Proxy 赋值 / delete 为 false 时报 TypeError (Q35); 没有 set trap 的 Proxy 上, setter 的 this 是 Proxy, 赋值会调 getOwnPropertyDescriptor / defineProperty trap; 原型链上的 Proxy 在赋值时调 set trap, 不再问 has trap; `Reflect.set` 返回实际结果, 会调原型上的 setter. 非严格代码里冻结目标经 Proxy 赋值仍静默. 严格代码里给原始值的属性赋值, 原型上有 setter 或 Proxy 时调用它 (不再先报错, setter 的 this 是原始值), 其余照旧报错; `copyWithin` 复制值为 undefined 的元素 (不再删除目标).
- 未改 (登记 Q34): 没有 get trap 时目标自身 getter 的 this, `in` 越过原型链上的 Proxy, `Object.setPrototypeOf` 的环检查调 getPrototypeOf trap, getOwnPropertyDescriptor trap 的访问器描述符与不变量, defineProperty / setPrototypeOf / ownKeys 的不变量与目标是 Proxy 的情形, `with (proxy)` 的名字查找. `super.x = v` 的 receiver 是 Proxy 时 (`putSuperProperty`) 仍按上游; 属性名形式的自增自减以原始值为 base 时仍按上游.
- 上游 PR (P8): 一个 PR: `OrdinarySet` / `OrdinaryDelete` 与 25 行钩子 (NativeProxy 4: 三个 `put` 方法体与 `getOwnPropertyDescriptor` 的 1 行; NativeReflect 3: `set`; ScriptableObject 3; ScriptRuntime 12: `deleteObjectElem` 3 与赋值三个入口各 3; NativeArray 2: `copyWithin`; WithScope 1) 加 `deleteProperty` 的 1 行; 依赖 P6.13 Q27 的 `ReflectKey.of` (随它的 PR 或排在它之后), 不依赖 class. `NativeProxy` 的 `TRAP_SET` 与 `AbstractEcmaObjectOperations.ordinarySet` 在 PR 里可以删除 (fork 里保留上游原样, 少改上游行). getOwnPropertyDescriptor 的空指针可以单独成一个 1 行的 PR.
- test262: properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式). 第一次 (只有前两个功能提交, 23 分 36 秒) 新增失败 1 (`copyWithin/return-abrupt-from-has-start.js`), 标签变化 2 (`put-value-prop-base-primitive*.js` all -> strict), 由此补上原始值为 base 的赋值与 `copyWithin`; 第二次 (58 分 5 秒) 两个 put-value 用例的严格模式仍因 Symbol 失败, 补上 Symbol 后用 Proxy / Reflect / Symbol / `language/types` 的有限运行核对 (2628 例, 失败 0, 正是这两个 "marked as failing but it does not"); 第三次 (39 分 43 秒) 失败登记 19968 -> 19925 个文件 (P6 的 `propdiff.py` 计数), 解锁 43, 新增失败 0, 标签变化 0: `built-ins/Proxy` 23 (`set` 13, `deleteProperty` 7, `defineProperty` 2, `getOwnPropertyDescriptor` 1), `built-ins/Reflect` 7 (`set` 6, `deleteProperty` 1), TypedArray `internals/Set` 7 (下标键不是规范的数字串 / 不是数字 / 是 Symbol, 越界且 receiver 不是对象, 含 BigInt), `JSON/parse/reviver-*-define-prop-err.js` 2, `language/types/reference/put-value-prop-base-primitive*.js` 2, `Array/prototype/splice/property-traps-order-with-species.js`, `Object/getOwnPropertyDescriptors/proxy-undefined-descriptor.js`. `built-ins/Proxy` 剩 28 个 (Q34), `built-ins/Reflect` 剩 1 个 (`ownKeys/return-on-corresponding-order-large-index.js`, 与本条无关). 之后的 `with (proxy)` 钩子只影响 `with` 对象为 Proxy 的赋值, `language/statements/with` 与 `built-ins/Proxy/has` 里用到 Proxy 与 `with` 的 16 个文件两模式逐个核对, 结果与 properties 一致 (12 个登记 non-strict 失败, 4 个通过), 未再重生成. 证据 `regen-p614.log` (第三次), `props-before-p614.properties`, `pd614/`, `t262-limited-p614.*`.
- 计时 (`bench-put-p614.txt`, `bench-put.js` 八种赋值形式, 修前是 P6.13 的构建, 修后是最终构建, JDK 21; 机器负载高, 同一构建两轮之间相差可达 25%): 每个形式单独一个进程, 修前修后交替 7 轮取中位数: 解释模式 assignOwn 1.03, createNew 1.00, createDeep 1.04, shadowProto 1.00, ctorThis 0.94, index 1.01, symbol 0.99, baseline (不赋值) 1.00; 编译模式 assignOwn 1.14, createNew 0.92, createDeep 1.07, shadowProto 1.01, ctorThis 0.87, index 0.99, symbol 0.94, baseline 0.96. 编译模式 assignOwn / createDeep / baseline 再各跑 15 轮: assignOwn 34.1 -> 37.3 ns (中位 1.09, 最小值 1.09, 均值 1.07), createDeep 1.02, baseline 0.96. 同一 JVM 两个类加载器交替的 A/B (`BenchPutAB.java`, 41 轮) 噪声更大 (解释模式 symbol 0.71, 编译模式 symbol 1.28, 两模式 baseline 0.99-1.05), 编译模式 assignOwn 1.00, 只作参考. 10% 硬门槛 (附录 C Q8): 解释模式全部达到; 编译模式样本最多的一次全部达到, assignOwn 在 1.09-1.14 之间, 与噪声同量级. 理论开销是 `base` 每一层多一次 `instanceof NativeProxy` 与赋值入口一次 `instanceof ScriptableObject`.
- 验证: 8a3a4b14e (登记 P6.14 与 Q33 已决), 710ac1441 (功能与 HOOKS.md) / 5b8105478 (`ProxySetAndDeleteTest` 9 例), e64720227 (原始值为 base 的赋值, `copyWithin`) / 02ed9fe58 (2 例), 209d00a5d (Symbol) / 59d06c2ef, 84898d5ca (`with (proxy)`) / 65cc40667 (1 例), fa9e648ac (只含 properties), 本条勾选提交 (NOTES, 附录 C Q34 / Q35, P8 附记); `ProxySetAndDeleteTest` 12 例两模式通过, Q33 复现脚本修前两模式 StackOverflowError, 修后 `ok 30 / ok 1 / no receiver ok 2` (`q33-repro-before.txt` / `q33-repro-after.txt`, 最终构建复跑相同). 五模块全量 (JDK 21, `--rerun-tasks`, 含 `spotlessCheck`, 25 分 13 秒): 第一次 (`with` 钩子之前) 149324 例 28 失败, 比 P6.13 多出上游 `NativeProxyTest.setTrapWithProxyAsReceiverViaWith`, 补上后 149325 例 27 失败, 与 P6.13 的 `current-failures-p613.txt` 逐条相同, 新增 0; 其中 Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 都是 Unicode 版本相关 (`language/identifiers/*-unicode-14/15*`, `RegExp/property-escapes`: properties 只能用 JDK 17 生成, 全量在 JDK 21 上跑). 钩子标记行 604 (class syntax 554, async 50), `HooksRegistryTest` 通过. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `full-tests-p614.log`, `current-failures-p614.txt`.

## P6.15 Proxy 其余的规范偏差 (2026-10-29, 附录 C Q34 = A, 维护者 19:06 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): P6.14 之后 test262 `built-ins/Proxy` 剩 28 个登记失败, 2 个是 unsupported (`preventExtensions/trap-is-undefined-target-is-proxy.js` 要 module, `revocable/tco-fn-realm.js` 要尾调用, 保持登记), 其余 26 个分六组 (ROADMAP P6.15). 新代码在四个新文件, 上游文件 43 行钩子 (含上游测试 3 行, HOOKS.md 第 3 节).
- (1) [[Get]] (`OrdinaryGet`, 10.5.8 第 7 步与 OrdinaryGet): 没有 get trap 时以原 receiver 调目标的 [[Get]], 目标沿自己的原型链查找, 目标的 getter 以 Proxy (或继承它的对象) 为 this; 上游把 start 换成目标. 原型链读取 (`getPropWalkingPrototypeChain` 三个重载, `getProperty` / `getSuperProperty` 经它) 在 Proxy 之后停下 (钩子行内的判断, 与 `OrdinaryGet.next` 相同, 写在行内的原因见计时): Proxy 的 get 已查过目标的整条链, 上游会再取 getPrototypeOf trap 的原型接着找 (trap 被调用, 结果也可能不同). 读不存在的属性不再调 getPrototypeOf trap.
- (2) HasProperty (`OrdinaryHas`, 10.5.7 与 OrdinaryHasProperty): `ScriptableObject.hasProperty` 三个重载 (`in`, `Reflect.has`, `with` 的绑定查找等) 沿原型链问自有属性, 遇到 Proxy 时交给它的 [[HasProperty]] (has trap 与不变量; 没有 trap 时目标的 HasProperty), 不再越过它. 进程里创建过 Proxy 之前 (`NativeProxy` 构造器调 `OrdinaryHas.created()` 置 volatile 标记 `proxies`), `hasProperty` 照上游 `getBase`: 链上不可能有 Proxy, 而每层判断 Proxy 的循环在编译模式下让沿原型链的 `in` 慢到 2 倍 (计时见下, Q39). 反序列化得到的 Proxy 不经构造器, 不置标记. `getBase` 不变 (其他上游查找仍把 `NativeProxy.has` 当作 "自有", HOOKS.md 第 8 节).
- (3) [[SetPrototypeOf]] (`OrdinarySetPrototype`, 10.5.2 与 OrdinarySetPrototypeOf): 普通对象的环检查经 `OrdinaryGet.next`, 遇到 Proxy 即停, 不调 getPrototypeOf trap (`Object.setPrototypeOf` 与 `__proto__` 的 setter 共用 `NativeObject.setPrototypeOf`, `Reflect.setPrototypeOf`). Proxy: trap 结果为 false 时 `Object.setPrototypeOf` 报 TypeError (`proxy refused to set the prototype`), `Reflect.setPrototypeOf` 返回 false; 为 true 且目标不可扩展时目标的原型必须与 V 相同, 否则 TypeError; 没有 trap 时目标的 [[SetPrototypeOf]] (含它的检查). 上游的 `Reflect.setPrototypeOf` 先取 Proxy 的原型与可扩展性 (调了 trap), 并丢掉 trap 结果.
- (4) [[GetOwnProperty]] (`OwnProperty.result`, 10.5.5 第 12-18 步): trap 返回的对象按 ToPropertyDescriptor 读六个字段 (HasProperty 再 Get, 顺序同规范; get / set 不可调用, 数据与访问器字段同时出现都报 TypeError), 补全后与目标的描述符比较 (IsCompatiblePropertyDescriptor, SameValue), 再查不可配置 / 不可写的不变量. 上游只读四个数据字段, 访问器变成 value 为 undefined 的数据属性, 不查不变量. HasOwnProperty (`AbstractEcmaObjectOperations.hasOwnProperty`: `Object.hasOwn`, `Object.prototype.hasOwnProperty` 等) 对 Proxy 改问 [[GetOwnProperty]] (上游问 has trap).
- (5) [[DefineOwnProperty]] (`OwnProperty.define`, 10.5.6): 沿没有 defineProperty trap 的 Proxy 走到底 (中间的 Proxy 有 trap 时调它的, 上游直接取最内层目标); trap 与不变量检查同上游, 比较改用 SameValue (上游 `Objects.equals` 把编译模式的 Double 1.0 与 Integer 1 当成不同). 普通对象以 TypeError 表示拒绝: `Object.defineProperty` 原样抛出 (消息不变, 上游 `NativeProxyTest.definePropertyFreezedWithoutHandler` 断言它), `Reflect.defineProperty` 为 false; Proxy 的 trap 结果为 false 时 `Object.defineProperty` 报 TypeError (`proxy refused to define property 'k'`), 不变量违反时两者都报 TypeError (上游的 `Reflect.defineProperty` 把它吞成 false). `Reflect.ownKeys` 对 Proxy 保留 ownKeys trap 的顺序 (上游把字符串排在 Symbol 之前). `Proxy.revocable` 的 revoke 改为不带 prototype 的 `LambdaFunction` (不是构造器). String 对象的下标 (10.4.3.2, ES6 起): `Object.defineProperty(new String('ab'), '0', d)` 与该字符的描述符 (不可写, 可枚举, 不可配置) 比较, 不兼容时按普通对象的消息报 TypeError, 兼容时不改动; 上游把它加成被 `get(int)` 遮住的隐藏属性 (静默成功), 是 `defineProperty/trap-is-missing-target-is-proxy.js` 的根因, 修 (5) 时发现.
- (6) `with (proxy)` (`OrdinaryHas.withValue` / `withHas`, 9.1.1.2.1 HasBinding 与 9.1.1.2.6 GetBindingValue): 名字查找 (`ScriptRuntime.nameOrFunction` 两个, `bind`, `WithScope.get`) 对 Proxy 先 HasProperty (has trap), 再读 `Symbol.unscopables`, 读值时再 HasProperty 后 Get; has 为真而值为 undefined 时取 undefined (上游落到外层作用域), 读值前绑定消失时严格模式 ReferenceError, 否则 undefined. 其他 `with` 对象照上游 (只 Get, 不看 @@unscopables, Q36). 上游 `NativeProxyTest.setTrapWithProxyAsReceiverViaWith` 的期望改为规范顺序 (它的注释写明了 "finally should be" 这个值; tests/src 3 行, AGENTS.md 第三节第 5 条). 核对时发现名字的复合赋值 (`x += 1`) 与 `typeof x` 先 `bind` 再按名字读值, 多一轮 has trap 与 @@unscopables (Q37); 读取, 调用, `x++` 同规范.
- 修复中补的: `NativeProxyTest.hasTargetNotExtensible` 断言 has trap 不变量的上游消息, `OrdinaryHas` 沿用原文. 第一版 `NativeObject.setPrototypeOf` 的钩子行超过 100 列, spotless 折成两行后第一行没有标记 (ErrorProne 的 StringConcatToTextBlock 随之崩溃), 改了 `OrdinarySetPrototype.object` 的参数类型, 钩子行不超过 100 列 (含标记).
- 行为变化 (宿主脚本可见, 都是规范行为): 没有 get trap 的 Proxy 上目标 getter 的 this 是 Proxy; `in` / `Reflect.has` 在原型链上遇到 Proxy 时以它为准; `Object.setPrototypeOf(proxy, v)` 在 trap 返回 false 时报 TypeError; `Object.getOwnPropertyDescriptor(proxy, k)` 返回访问器描述符, 非法或违反不变量的 trap 结果报 TypeError; `hasOwnProperty` / `Object.hasOwn` 对 Proxy 调 getOwnPropertyDescriptor trap 而不是 has trap; `Object.defineProperty(proxy, ...)` 在 trap 返回 false 时报 TypeError, `Reflect.defineProperty` 违反不变量时报 TypeError; `Reflect.ownKeys(proxy)` 的顺序; `new revoke()` 报 TypeError; 给 String 对象的下标定义不兼容的属性报 TypeError (上游静默); `with (proxy)` 调 has trap 并读 `Symbol.unscopables`. 普通对象 (链上没有 Proxy) 的读取, `in` 与 `with` 结果不变.
- 未改 (登记): `with` 对普通对象不看 `Symbol.unscopables` (Q36); `with (proxy)` 里复合赋值与 `typeof` 的二次解析 (Q37); `__proto__` 的读写 (`SpecialRef`) 对 Proxy 不经 get / set trap, 赋值的环检查调 getPrototypeOf trap (Q38); `Object.defineProperties` / `Object.create` 的第二个参数对 Proxy 仍丢掉 [[DefineOwnProperty]] 的 false; `propertyIsEnumerable` 与 `for-in` / `Object.keys` 对 Proxy 按上游; `getBase` 的其他使用者 (HOOKS.md 第 8 节); 编译模式 `with` 查找的计时 (Q40, 见计时).
- 上游 PR (P8): 一个 PR: 四个新文件与 40 行钩子 (NativeProxy 9, ScriptableObject 6, NativeObject 5, NativeReflect 7, NativeString 6, AbstractEcmaObjectOperations 3, ScriptRuntime 3, WithScope 1) 加上游测试 `NativeProxyTest` 3 行 (合计 43); `in` 的守卫 (`OrdinaryHas.proxies`, NativeProxy 构造器 1 行与 `hasProperty` 3 行) 是否随 PR 由评审定 (Q39); 新文件不依赖 P6.13 / P6.14 的代码, 但与 P6.14 的 PR 同改 `NativeProxy` / `WithScope` / `ScriptableObject`, 排在它之后; 不依赖 class, `ProxyInternalMethodsTest` 不用 class, 可原样用. `NativeProxy` 的 `TRAP_DEFINE_PROPERTY` / `TRAP_SET_PROTOTYPE_OF` 与 `AbstractEcmaObjectOperations.isCompatiblePropertyDescriptor` 在 PR 里可以删除 (fork 保留上游原样). String 下标 (NativeString 6 行加 `OwnProperty.stringIndex`) 与 `with (proxy)` (ScriptRuntime 3, WithScope 1, `OrdinaryHas.withValue` / `withHas`) 也可以各自单独成 PR.
- test262: 修后先用 `built-ins/Proxy` 的 28 个登记文件与 `language/statements/with` 里用到 Proxy 的 8 个逐个跑两模式 (`run262.py`), 再跑有限范围 (Array, JSON, Object, Proxy, Reflect, String, `language/expressions/in`, `language/statements/with`, `language/types`; 33738 例, 失败 0, 32 个 "marked as failing but it does not"); properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式, 24 分 39 秒): 失败登记 19925 -> 19892 个文件 (`propdiff.py`), 解锁 33, 新增失败 0, 标签变化 0: `built-ins/Proxy` 26 (`has` 8, `setPrototypeOf` 6, `getOwnPropertyDescriptor` 5, `defineProperty` 3, `get` / `ownKeys` / `revocable` / `set` 各 1), `language/statements/with` 6 (`*-with-proxy-env.js` 5 个, `has-property-err.js`), `language/expressions/object/prop-def-id-eval-error-2.js` (`with (proxy)` 里 has trap 抛错). `built-ins/Proxy` 剩 2 个 unsupported, `built-ins/Reflect` 剩 1 个 (`ownKeys/return-on-corresponding-order-large-index.js`, 同 P6.14, 与本条无关). 之后的守卫 (8925c53ab) 只改创建 Proxy 之前的执行路径, 结果不变, 未再重生成 (全量的 Test262SuiteTest 覆盖). 证据 `regen-p615.log`, `props-before-p615.properties`, `pd615/`.
- 计时 (`bench-get.js` 18 种形式: 读全局变量的 getOwn / getProto / getDeep / getMiss / method / index, `in` 的 inOwn / inDeep / inMiss, `with` 块内的 withName / withOuter, 读局部变量的 getProtoL / getDeepL / getMissL / inOwnL / inDeepL / inMissL, baseline (只循环); 都是普通对象, 进程里没有 Proxy; 修前是 P6.14 的构建 564167be6, JDK 21, 每个形式单独一个进程, 修前修后交替, 9 或 21 轮取中位数之比; 机器被其他会话占满, 同一构建两轮之间相差可达 30%, 编译模式沿原型链的 `in` 是双峰 (inDeepL 12-13 或 21-24 ns, inDeep 25-28 或 34-40 ns)). 经过: (a) 第一次对照无效: 修前的类用 javac 不带 `-g` 编译, Gradle 带 `-g`, 不带时 javac 折叠 final 局部变量, 字节码不同 (`ScriptRuntime.class` 129917 / 157020 字节); 改用 `javac -g -nowarn -encoding UTF-8 --release 17`, 与 Gradle 的产物逐字节相同. (b) 第一版 `hasProperty` 直接走 `OrdinaryHas.has` (原型链上每层先判断 Proxy 再问自有属性), 编译模式沿原型链的 `in` 慢到 2.2 倍 (inDeepL 12.5 -> 28 ns, 读全局变量的 inDeep / inMiss 1.17-1.25); 判断放在 `has` 之后时 C2 能把它折叠掉, 但遇到 Proxy 会先调它的 `has` (多一次 has trap), 不能用; 改为守卫 (Q39, 8925c53ab): 进程里没有创建过 Proxy 时照上游 `getBase`; 守卫写在 `OrdinaryHas.has` 里仍偏慢 (中位 1.71, 双峰), 写在 `hasProperty` 入口后 21 轮 inDeepL 1.01, inDeep 1.09, inMiss 1.07. (c) 8925c53ab 的全表 (9 轮) 里读全局变量的 inDeep / inMiss 仍为 1.15 / 1.10, 读局部变量的 1.01-1.04; 21 轮三方交替隔离 (`bench-get-p615-steps.txt`): 守卫去掉 volatile 1.12 / 1.12 (无变化), 去掉 `hasProperty` 的守卫行 1.14 / 1.08, 换回修前的 ScriptableObject 0.97 / 1.00, 换回修前的 ScriptRuntime 1.13 / 1.10: 开销来自读取循环钩子经 `OrdinaryGet.next` 多出的一层调用 (循环里读全局变量 `deep` 的名字查找经过它), 与 `in` 本身无关; 把同一判断写在钩子行内 (4c06480fc) 后 1.00 / 1.01, 同轮 getDeep 1.02, getMiss 1.02. (d) 4c06480fc 的全表时负载降低 (数值约为之前的一半), 编译模式 withOuter (`with (env) { s += outer }`, 名字在 with 对象上找不到, 落到外层) 1.27, 21 轮 1.19; 隔离: 换回修前的 ScriptRuntime 或 WithScope (`with` 的钩子) 1.12 / 1.13, 两者同时换回 1.31, 换回修前的 ScriptableObject 1.30 (双峰), 8925c53ab 0.83 / 0.99, 4c06480fc 同轮 1.03 / 1.41: 读取循环加了判断后 43 字节, 超过 HotSpot 的 MaxInlineSize (35), `-XX:+PrintInlining` 显示不热的调用点 "callee is too large" (修前 32 字节, 调 `next` 的写法 30 字节, 处处内联); 循环里加任何判断都超过 35 字节 (最紧的写法 36). 又试了守卫放到 `getProperty` 入口 (读取循环恢复上游, 建过 Proxy 之后改走 `OrdinaryGet.get`): volatile 时 getDeep 1.15, inDeep 1.15, withOuter 1.19; 非 volatile 时 withOuter 0.99, 但 inDeep 1.18, inMiss 1.13, getDeep 1.09, 都不采用. 两种可行写法里, 行内判断的编译模式 `in` 与读取更好, 调 `next` 的 `with` 更好, 保留行内判断, 登记 Q40 (已按推荐先行). 最终构建 (4c06480fc) 全表 9 轮 (`bench-get-p615.txt`): 解释模式 getOwn 0.97, getProto 0.99, getDeep 1.01, getMiss 1.04, method 1.11 (21 轮 0.98), index 0.98, inOwn 0.96, inDeep 0.96, inMiss 1.02, withName 1.00, withOuter 1.05 (21 轮 1.06), getProtoL 1.00, getDeepL 1.01, getMissL 1.03, inOwnL 0.99, inDeepL 0.97, inMissL 1.01, baseline 1.00; 编译模式 getOwn 1.06, getProto 1.06, getDeep 1.00, getMiss 0.99, method 0.98, index 0.91, inOwn 1.46 (21 轮 1.04, 另一轮 0.84; 修后双峰 8-11 或 15-21 ns), inDeep 1.02, inMiss 1.03, withName 0.88, withOuter 1.27, getProtoL 0.96, getDeepL 1.05, getMissL 1.07, inOwnL 0.85, inDeepL 1.05, inMissL 1.00, baseline 0.94. 4c06480fc 在其余各轮 21 轮对照里: inDeep 0.97-1.10, inMiss 1.01-1.09, getDeep 1.01-1.02, getDeepL 1.07-1.12 (修前修后都是双峰 14 或 32 ns), withOuter 1.03-1.41. 创建过 Proxy 之后 (`bench-get-proxy.js`: 先建一个 Proxy, 再跑同样的普通对象形式, 守卫关闭; 8925c53ab 的构建, `in` 的路径与最终构建相同; `bench-get-p615-proxy.txt`, 9 轮): 编译模式沿原型链的 `in` 为修前的 1.15-2.12 倍 (inOwnL 1.20, inDeepL 2.12, inMissL 1.20, inDeep 1.27, inMiss 1.15), 解释模式 0.90-1.24, 是 Q39 记下的代价. 10% 硬门槛 (附录 C Q8, 进程里没有 Proxy): 解释模式全部达到 (宿主在 ART 上走解释模式); 编译模式读取与 `in` 达到, 个别形式 (inDeep, getDeepL, inOwn) 在单轮里到 1.10-1.46, 都是双峰造成, 同一形式样本更多的轮次在 1.10 以内或贴线, 与 P6.14 的 assignOwn 同类; 编译模式 withOuter 未达到 (1.03-1.41, 多数轮 1.2-1.3), 登记 Q40.
- 验证: 提交 a2e672029 (登记 P6.15 与 Q34 / Q35 已决), 227884f97 (功能与 HOOKS.md), e205746fd (`ProxyInternalMethodsTest` 7 例, 每例 `assertWithAllModes_ES6`), c021cf3da (只含 properties), 8925c53ab (`in` 的守卫, Q39), 4c06480fc (读取循环的判断写在钩子行内), 本条勾选提交 (NOTES, 附录 C Q36-Q40, P8 附记); `ProxyInternalMethodsTest` 7 例, `ProxySetAndDeleteTest` 12 例, `HooksRegistryTest` 通过. 五模块全量 (JDK 21, `--rerun-tasks`, 含 `spotlessCheck`): 8925c53ab 上 47 分 34 秒, 4c06480fc 上 23 分 43 秒, 两次都是 149332 例 (P6.14 的 149325 加 `ProxyInternalMethodsTest` 7) 27 失败 21 跳过, 与 P6.14 的 `current-failures-p614.txt` 逐条相同, 新增 0; 上游 `NativeProxyTest` 只有基线里的 `ctorMissingArgs` / `ctorWrongArgs`, `NativeReflectTest` 只有基线里的 `applyArgumentsListNotFunction`; Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 同 P6.14 (Unicode 版本相关). 钩子标记行 647 (class syntax 597, async 50; `rhino/src/main/java` 637, `tests/src` 10), 本条新增 43. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `full-tests-p615.log` (4c06480fc 的那次), `current-failures-p615.txt`, `bench-get-p615.txt`, `bench-get-p615-steps.txt`, `bench-get-p615-proxy.txt`, `bench-get*.js`, `bench-get*-run*.py`.

## P6.16 `with` 与 `__proto__` 的规范偏差 (2026-10-30, 附录 C Q36 / Q37 / Q38 = A, 维护者 07:5x 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): (1) Q36 `with` 对普通对象只做 HasProperty / Get, 不读 `Symbol.unscopables` (P6.15 只给 Proxy 做了 HasBinding), `with (arr)` 里 `keys` / `values` / `includes` 等仍从数组上找到; 读值与写入前不再查绑定是否还在 (@@unscopables 的 getter 或旧值的 getter 删掉绑定后, 严格模式应报 ReferenceError). (2) Q37 名字的复合赋值的 IR 是 `SETNAME(BINDNAME x, op(NAME x, r))`, 读值的 NAME 再解析一次; `typeof x` 先 `bind` 再 `bound.get`, `WithScope.get` 又走一遍 HasBinding; `with (proxy)` 里多一轮 has trap 与 @@unscopables. (3) Q38 `SpecialRef` 对 `__proto__` 直接 `getPrototype` / `setPrototype`, Proxy 的 get / set trap 不被调用, 环检查沿 `getPrototype` 走 (对 Proxy 调 getPrototypeOf trap).
- Q36 (`OrdinaryHas`, 9.1.1.2.1 HasBinding, 9.1.1.2.5 SetMutableBinding, 9.1.1.2.6 GetBindingValue): `withValue` (名字读取与调用, `WithScope.get`) 与 `withHas` (`bind`: 赋值, 复合赋值, `typeof`, `delete` 等) 对一切 `with` 对象按 HasBinding: HasProperty 为真后读 `@@unscopables` (沿原型链找自有属性, 遇到 Proxy 经它的 [[Get]]), 它是对象且对应属性 ToBoolean 为真时视为没有绑定; 读值按 GetBindingValue (再 HasProperty, 不在时严格模式 ReferenceError, 否则 undefined). 守卫 (`unscopables` 返回 NOT_FOUND 表示 "什么也没读"): 进程里没建过 Proxy 时先 `getBase` (同上游), 原型链上没有 `@@unscopables` 自有属性时直接 `base.get`, 与上游一样只查一次; 有 `@@unscopables` (例如数组) 或建过 Proxy 时按规范的步骤. 严格模式代码的赋值 (`strictSetName` 1 行钩子, `OrdinaryHas.strictSet`) 与名字的自增自减 (`doScopeIncrDecr` 1 行, `incrDecrPut`, d1e2cc4cd) 写入前 HasProperty, 绑定已不在时 ReferenceError; 非严格模式照旧 Set (规范同样会重新建出属性). E4X 的 with 对象 (`XMLObject`) 照上游.
- Q37: IRFactory 给复合赋值的 NAME 读取打标记 (`ClassOp.markBoundRead`, `Node.CLASS_PROP`); NodeTransformer 把局部变量的 NAME 变为 GETVAR 后标记不起作用 (局部变量照旧). 后端看到标记时复制 `bind` 的结果 (`DUP`), 在它上面读值 (`OrdinaryHas.boundValue`): `with` 作用域按 GetBindingValue, 其他作用域 `bound.get` (取不到时照旧按名字查找), 未解析 (bind 为 null) 报 ReferenceError. 解释器新 icode `CLASS_BOUND_NAME` (链尾, `ClassChainUniquenessTest` 登记), 编译器 `ClassBodyCodegen.boundRead` 调 `ClassRuntime.boundValue`. `typeofName` 经 `OrdinaryHas.typeofValue` (`with` 作用域只做 GetBindingValue). `with (proxy) { p += 1 }` 的 trap 序列修前 has, @@unscopables, has, @@unscopables, has, get, has, set, 修后 has, @@unscopables, has, get, has, set (规范). 生成器里跨 `yield` 的复合赋值 (`x += yield 5`) 栈上的作用域照常保存.
- Q38: `SpecialRef.createSpecial` 对 Proxy 用 `SPECIAL_NONE` (按普通属性 `__proto__` 读写: get / set trap, 没有 trap 时目标原型链上的 `Object.prototype.__proto__` 访问器, 以 Proxy 为 this, 再到 getPrototypeOf / setPrototypeOf trap); 赋值的环检查改用 `OrdinaryGet.next` (遇到 Proxy 即停, 同 P6.15 的 OrdinarySetPrototypeOf). 普通对象的 `__proto__` 照旧 (AGENTS.md 第五节的基线差异).
- 复现与核对: 会话 scratchpad 的 `q37.js` / `q38.js` 修前修后两模式对照 (修后 `get:__proto__,getPrototypeOf` / `set:__proto__,setPrototypeOf`, 环检查不调 trap, 原型为 null 的目标读出 undefined). properties 第一次重生成跑到一半时发现严格模式 `with` 里的 `x++` 在绑定被删后不报 ReferenceError (prefix / postfix increment / decrement 的 `*-calls-putvalue-lhs-newvalue-.js` 4 个), 中止, 补 d1e2cc4cd 后重跑.
- 行为变化 (宿主脚本可见, 都是规范行为): `with (arr)` 里 `Array.prototype[Symbol.unscopables]` 列出的名字 (`keys`, `values`, `entries`, `includes`, `at`, `flat` 等) 不再从数组上找到, 落到外层作用域; 任何对象的 `Symbol.unscopables` 在 `with` 里生效, 其 getter 抛错会传播; 严格模式代码里 `with` 绑定在求值中途被删除时报 ReferenceError; `with (proxy)` 里复合赋值与 `typeof` 少一轮 has trap 与 @@unscopables; `proxy.__proto__` 的读写经 get / set trap. 没有 `with` 的代码, 普通对象的 `__proto__` 不变.
- 未改 (登记): 严格模式代码给全局对象上的绑定赋值不查绑定是否还在 (Q41, test262 16 个); 名字的逻辑赋值写入时再解析绑定 (Q42, test262 无用例); TypedArray 在 receiver 原型链上时数字规范字符串键的 [[Set]] (Q43, test262 9 个); E4X 的 `with` 对象; 2 个 async-arrow-function 的 `unscopables-with*.js` 仍是 unsupported (P9).
- 上游 PR (P8): 10 行钩子 (ScriptRuntime 3: `strictSetName`, `doScopeIncrDecr`, `typeofName`; IRFactory 1; Icode 2; CodeGenerator 1; BodyCodegen 1; SpecialRef 2) 加 fork 文件里的部分 (`OrdinaryHas` 的 `withValue` / `withHas` / 守卫 / `boundValue` / `typeofValue` / `strictSet` / `incrDecrPut`, `ClassOp.markBoundRead` / `isBoundRead`, `ClassInterpreter` 的 `CLASS_BOUND_NAME`, `ClassBodyCodegen.boundRead`, `ClassRuntime.boundValue`). 依赖 P6.15 的 `OrdinaryHas` 与 `OrdinaryGet.next`, 排在它的 PR 之后; 上游没有 `Node.CLASS_PROP` 与 fork 的 icode 链, Q37 在 PR 里改用自己的 Node 属性与 Icode; Q36 (含严格模式的赋值与自增自减), Q37, Q38 可各自单独成 PR; `WithScopeAndProtoTest` 不用 class, 可原样用.
- test262: properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式, 17 分 4 秒): 失败登记 19892 -> 19854 个文件 (`propdiff.py`), 解锁 38, 新增失败 0, 标签变化 0. 分布: Q36 19 (`language/statements/with` 9: `binding-blocked-by-unscopables.js`, `get-` / `set-mutable-binding-binding-deleted-in-get-unscopables*.js` 4 个, `unscopables-get-err.js`, `unscopables-inc-dec.js`, `unscopables-prop-get-err.js`, `set-mutable-binding-binding-deleted-with-typed-array-in-proto-chain-strict-mode.js` (严格模式先报 ReferenceError); function / arrow-function / generators 的 `unscopables-with*.js` 10 个), Q37 1 (`set-mutable-binding-idref-compound-assign-with-proxy-env.js`), Q38 1 (`built-ins/Object/prototype/__proto__/set-cycle-shadowed.js`), 严格模式 `with` 作用域的 SetMutableBinding 16 (`compound-assignment-operator-calls-putvalue-lref--v-*.js` 的偶数号与无号 11 个, prefix / postfix increment / decrement 的 `*-calls-putvalue-lhs-newvalue-.js` 4 个, `assignment-operator-calls-putvalue-lref--rval-.js`; 奇数号与 `-1` 是全局对象版本, Q41), `language/expressions/object/prop-def-id-eval-error.js` 1 (`with` 里 `({ attr })` 读 @@unscopables 抛错). 预期约 19, 多出的 19 个都是同一处修正 (严格模式的 SetMutableBinding 与普通对象的 @@unscopables) 覆盖的姊妹用例. `language/statements/with` 剩 12 个 (完成值 2, async 2, 声明位置 6, `labelled-fn-stmt.js`, TypedArray 的非严格版 (Q43)). 证据 `regen-p616.log`, `props-before-p616.properties`, `pd616/`.
- 计时 (`bench-p616.js` 30 种形式: P6.15 的 18 种 (读取, `in`, `with` 块内的 withName / withOuter) 加 `with` 块内的 withRead / withReadOuter (赋给局部变量, 命中 / 落到外层), withCall, withTypeof / withTypeofOuter, withSet, withArr (`with (arr)` 读 `length`, 走 @@unscopables 的路径), 复合赋值 globalCompound (全局变量) / actCompound (有 activation 的函数里的局部变量, 经 `CLASS_BOUND_NAME`), typeofGlobal, protoGet / protoSet (普通对象的 `__proto__`); 都是普通对象, 进程里没有 Proxy; 修前是 83b065f1b 的 Gradle 产物 (会话 scratchpad `before/`), 修后是全量那次的 Gradle 产物 (cb4ed83b4), JDK 21, 每个形式单独一个进程, 修前修后交替, 9 轮全表, 超过 1.1 的形式 21 轮复测). 机器被其他会话占用 (12 线程 CPU 负载约 60%, 宿主构建), 解释模式的绝对值约为 P6.15 时的 2 倍, 同一形式在一轮之内也随负载漂移 (编译模式 getDeep 25 -> 55 ns); 噪声: 同一构建的 A/A 21 轮 getDeep 1.08, getMiss 0.99, protoSet 0.94, protoGet 0.98; 修后换回修前的 `SpecialRef` 对修后 (`__proto__` 的路径相同) protoSet 1.05, protoGet 1.14. 全表 9 轮 (`bench-p616.txt`): 解释模式 getOwn 1.02, getProto 0.91, getDeep 1.08, getMiss 0.99, method 0.83, index 0.97, inOwn 1.01, inDeep 0.99, inMiss 1.02, withName 0.91, withOuter 0.79, getProtoL 0.99, getDeepL 0.95, getMissL 0.93, inOwnL 0.95, inDeepL 1.28 (21 轮 0.98), inMissL 1.15 (21 轮 1.04), withRead 1.13 (21 轮 1.01), withReadOuter 0.84, withCall 0.96, withTypeof 0.90, withTypeofOuter 0.95, withSet 0.95, withArr 1.13 (21 轮 0.94), globalCompound 1.01, actCompound 1.09 (21 轮 1.05), typeofGlobal 1.01, protoGet 1.03, protoSet 0.95, baseline 1.01; 编译模式 getOwn 0.97, getProto 1.00, getDeep 1.12 (21 轮 1.14 / 1.09, A/A 1.08), getMiss 1.13 (21 轮 1.11, A/A 0.99), method 0.97, index 0.89, inOwn 1.68 (21 轮 0.85; 修前修后都是双峰 10 或 20 ns), inDeep 1.40 (21 轮 1.09), inMiss 1.14 (21 轮 1.06), withName 0.94, withOuter 0.63, getProtoL 0.99, getDeepL 0.88, getMissL 1.03, inOwnL 0.94, inDeepL 1.04, inMissL 0.94, withRead 1.04, withReadOuter 0.65, withCall 0.94, withTypeof 0.97, withTypeofOuter 0.83, withSet 1.02, withArr 0.76, globalCompound 0.92, actCompound 1.02, typeofGlobal 1.09 (21 轮 1.00), protoGet 0.86 (21 轮 1.11), protoSet 1.31 (21 轮 1.12, 再一轮 0.92), baseline 1.00 (复测 `bench-p616-21.txt`, A/A 与隔离 `bench-p616-steps.txt`). 结论: 10% 门槛 (附录 C Q8) 下没有可复现的超标: 解释模式 21 轮全部在 1.05 以内; 编译模式 P6.16 改到的形式 (`with` 块内, 复合赋值, `typeof`, `__proto__`) 在 1.04 以内, 只有 `__proto__` 单轮到 1.11-1.31, 复测 0.92, `SpecialRef` 相同的对照也有 1.14; 超过 1.1 的 getDeep / getMiss / `in` 走的路径本条没有改动, A/A 同量级. 编译模式 withOuter / withReadOuter 0.63 / 0.65: 普通对象的 `with` 查找改为先 `getBase` (与 `in` 同一上游循环), 不再经 P6.15 超过 MaxInlineSize 的读取循环, Q40 记下的变慢随之消失 (解释模式 0.79 / 0.84). 修前的类在会话结束时随 scratchpad 删除, 要在轻负载下复测时按 83b065f1b 重建 (Gradle 产物, 见 P6.15 计时 (a) 的 `-g`).
- 验证: 提交 f0e1b0932 (登记 P6.16 与附录 C Q36-Q40 已决), fc6e35b2a (Q36 功能与 HOOKS.md), a2bb55b17 (Q37), aa27b5cb9 (Q38), 7a0f77c30 (`WithScopeAndProtoTest`, 每例 `assertWithAllModes_ES6`), d1e2cc4cd (严格模式的名字自增自减, 测试补断言), cb4ed83b4 (只含 properties), 本条勾选提交 (NOTES, HOOKS.md 第 1 / 8 节, 附录 C Q41-Q43, P8 附记); `WithScopeAndProtoTest` 7 例, `ProxyInternalMethodsTest`, `ProxySetAndDeleteTest`, `HooksRegistryTest`, `ClassChainUniquenessTest` 通过. 五模块全量 (JDK 21, `--rerun-tasks`, 含 `spotlessCheck`, 29 分 9 秒, 与宿主构建同时): 149339 例 (P6.15 的 149332 加 `WithScopeAndProtoTest` 7) 27 失败 21 跳过, 与 P6.15 的 `current-failures-p615.txt` 逐条相同 (含消息), 新增 0; Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 同 P6.15 (Unicode 版本相关). 钩子标记行 657 (class syntax 607, async 50; `rhino/src/main/java` 647, `tests/src` 10), 本条新增 10. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `full-tests-p616.log`, `current-failures-p616.txt`, `bench-p616*.txt`, `bench-p616.js`, `bench-p616-run.py`.

## P6.17 严格模式的全局赋值, `with` 里名字的逻辑赋值, TypedArray 不是 receiver 时数字键的 [[Set]] (2026-10-30, 附录 C Q41 / Q42 / Q43 = A, 维护者 11:2x 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): (1) Q41 严格模式代码给全局对象上的绑定赋值 (`x = v`, `x op= v`, `x++` / `--x`) 写入前不查绑定是否还在, 绑定在求值右侧或旧值的 getter 里被删除时重新建出属性 (P6.16 只改了 `with` 作用域). (2) Q42 名字的逻辑赋值由 P6.7 降为 `x || (x = v)`, 写入的 BINDNAME 在读取之后再解析: `with (proxy)` 里写入前多一轮 has 与 @@unscopables; 读取时 getter 删掉了 with 对象上的绑定, 写入落到外层作用域 (规范写回 with 对象, 严格模式 ReferenceError); 读取时绑定出现在更内层的 with 对象上, 写入随之移过去. (3) Q43 TypedArray 在 receiver 的原型链上 (或 `Reflect.set` 指定别的 receiver) 时, `OrdinarySet.base` 只认 `has`: 有效下标停在 TypedArray, 由它的 put 写进 TypedArray (规范写到 receiver); 无效下标 (`-1`, `1.5`, `-0`, `NaN`, `Infinity`, 越界) 继续沿 TypedArray 的原型找, 最后在 receiver 上新建属性, 途中原型上的 setter 被调用 (规范返回 true 不写入, 不问原型); `Reflect.set` 只处理了整数下标, receiver 是 TypedArray 时对无效下标也返回 true.
- Q41 (`OrdinaryHas.strictGlobalSet`, 9.1.1.4.5 SetMutableBinding 经对象记录 9.1.1.2.5): `strictSet` 对顶层作用域 (`TopLevel`) 先看词法绑定 (`getMap().query`, 有则返回 false, 由调用者照旧写入), 否则在全局对象上用 `OrdinarySet.base` 找有该属性的对象: 这一次查找兼作 HasProperty 与写入的 base (修前 `TopLevel.put` 同样只查一次), 遇到 Proxy 时先问它的 has trap; 没有时 ReferenceError, 有则 `base.put(name, global, value)`. 名字的自增自减: `doScopeIncrDecr` 拿不到 Context, `nameIncrDecr` 在调它之前把严格性写进 mask 的第 30 位 (`OrdinaryHas.incrDecrMask`, 1 行钩子), `incrDecrPut` 看这一位. 试过的写法: 先 `TopLevel.has` 再 put (两次查找) 编译模式严格赋值 1.25-1.39, 弃; 给 `doScopeIncrDecr` 加 Context 参数, spotless 把参数拆成 5 行不带标记的行, 弃; 自增路径里取线程的 Context 也嫌贵, 弃.
- Q42 (`LogicalAssignment`, `ClassOp.LOGICAL_NAME`, 13.15.2 的 LogicalAssignment 只求一次引用): 名字目标的逻辑赋值包进 `LOGICAL_NAME`, 读与写用同一次 `bind` 的结果 (`OrdinaryHas.logicalBind`: 最内层就是非 E4X 的 `with` 作用域时直接 HasBinding (`withHas`, 没有绑定再从它的外层 `bind`, be87c090a), 更外层有 `with` 作用域时 `ScriptRuntime.bind`, 没有时 NOT_FOUND, 读写照旧各自按名字查找). 解释器 icode `CLASS_LOGICAL_BIND` (链尾, `ClassChainUniquenessTest` 登记): step 0 压入绑定与读到的值 (`boundValue`, 读取的 NAME 本身不生成指令), 运算符照上游的 OR / AND / NULLISH 生成, 写入的 BINDNAME 是 step 1 (`logicalTarget`: 由绑定得到作用域), SETNAME / STRICT_SETNAME 照旧 (严格模式经 P6.16 的 `strictSet`, 绑定已不在时 ReferenceError), step 2 丢掉值下面的绑定. 编译器 `ClassBodyCodegen.logicalName` 手写同样的序列, 短路判断用 `MATH:TOBOOLEAN` 的 invokedynamic (第一版用 invokestatic `ScriptRuntime.toBoolean`, 编译模式 1.9-2.4 倍; ToBoolean 换成 invokedynamic 后与修前同级). 被 NodeTransformer 变成局部变量的名字 (`isLogicalName` 为 false) 照旧生成运算符. 只在作用域链上可能有 `with` 作用域时包 `LOGICAL_NAME` (`mayBeInWith`: 名字的 AST 祖先里有 `with` 语句, 含外层函数的, 或 `compilerEnv.isInEval()`), 其他地方生成与修前相同的码: 解释模式 logicalGlobal 在 icode 合并之后仍是 1.17 / 1.21 (多一条 icode 与作用域链遍历), 加这个判断后 1.00. `OrdinaryHas.bindingValue` 在进程里没有 Proxy 时先 Get, 取到值即为绑定的值 (没有 trap 能看到省掉的 HasProperty), 取不到再按 GetBindingValue. `with (proxy)` 里 `p ||= 5` (p 为假) 的 trap 序列修前 has, @@unscopables, has, get, has, @@unscopables, has, set, 修后 has, @@unscopables, has, get, has, set (规范); 生成器里跨 `yield` 的右侧照常.
- Q43 (`OrdinarySet`, 10.4.5.5 TypedArray 的 [[Set]]): CanonicalNumericIndexString 由 `canonicalNumeric` 判断, 含上游 `ScriptRuntime.canonicalNumericIndexString` 不算的 "NaN" (上游注释 "According to tests, "NaN" is not a number"). `base` 遇到 TypedArray 且键是数字规范字符串 (int 键都是) 即停; TypedArray 的 put 两个重载各 1 行钩子 (`ClassRuntime.typedArrayPut`, 另 1 行 import): receiver (`start`) 不是它自己时, 有效下标在 receiver 上 put (新建数据属性; 不可扩展时照 `ScriptableObject` 的规则, 严格模式 TypeError; 数组更新 length), 无效下标不写, 返回而不再交给原型; receiver 是它自己时照旧. `set` (`Reflect.set` 与 Proxy) 的 TypedArray 分支对不是下标的数字规范字符串返回 true (receiver 是它自己时照旧 put), receiver 是 TypedArray 时按它的 [[DefineOwnProperty]] (有效下标写元素, 无效下标 false). 值不在不写入的路径上转换 (test262 要求 valueOf 不被调用).
- 复现与核对: 会话 scratchpad 的 `q41.js` / `q42.js` / `q42b.js` / `q43.js` / `e42.js` (eval 与 `with` 里嵌套的函数) 修前修后两模式对照, 测试草稿 `t41.js` / `t43.js` 先在修前的类上确认修前行为. 测试草稿第一次失败两例都是草稿本身的问题 (删除绑定的 getter 被前一个运算符先读掉), 改为每个运算符各用一个新对象.
- 行为变化 (宿主脚本可见, 都是规范行为): 严格模式代码 (含 class 体) 给全局变量赋值时若该属性在求值中途被删除, 报 ReferenceError, 不再重新建出; `with` 里名字的逻辑赋值少一轮 has trap 与 @@unscopables, 读取时绑定被删除 (getter) 则非严格写回 with 对象, 严格模式 ReferenceError, 读取时出现在内层 with 对象上的绑定不再改变写入的位置; 以 TypedArray 为原型的对象, 有效下标的赋值写在对象自己身上 (修前写进 TypedArray), `-1` / `1.5` / `NaN` / 越界下标等的赋值什么也不写 (修前在对象上新建属性), TypedArray 原型上为这些键定义的访问器不再被调用; `Reflect.set(ta, k, v, other)` 的结果按规范. 没有 `with` 的逻辑赋值, 普通的 TypedArray 下标读写, 非严格的全局赋值不变.
- 未改 (登记): TypedArray 自己的内部方法对数字规范字符串键的偏差 ("NaN" 按普通键, `defineProperty` 对非整数键写入取整后的下标; `built-ins/TypedArrayConstructors/internals` 仍登记 45 个, 不含 SharedArrayBuffer 的 unsupported), 附录 C Q44; HOOKS.md 第 8 节 P6.17 的其余限制 (`with` 作用域直接作为执行作用域的脚本, E4X 过滤谓词, `putSuperProperty`, V2 指令类, 非 `TopLevel` 的顶层作用域).
- 上游 PR (P8): 5 行钩子 (ScriptRuntime 1 `nameIncrDecr`, Icode 1 `CLASS_LOGICAL_BIND`, NativeTypedArrayView 3) 加 fork 文件里的部分. Q41: `OrdinaryHas.strictGlobalSet` / `incrDecrMask` / `STRICT_INCR_DECR`, 依赖 P6.16 的 `strictSet` / `incrDecrPut` 与 `strictSetName` / `doScopeIncrDecr` 两行钩子. Q42: `LogicalAssignment` 的 `LOGICAL_NAME` 与 `mayBeInWith`, `ClassOp` 的标记, `ClassInterpreter` 的 `CLASS_LOGICAL_BIND`, `ClassBodyCodegen.logicalName`, `ClassRuntime.logicalBind` / `logicalTarget`, `OrdinaryHas.logicalBind` / `logicalTarget` 与 `bindingValue` 的先 Get; 依赖 P6.7 的 `LogicalAssignment` 与 P6.16 的 `boundValue` / `strictSet`, 随 P6.7 的 PR 或排在它之后; 上游没有 `Node.CLASS_PROP` 与 fork 的 icode 链, PR 里改用自己的 Node 属性与 Icode. Q43: `OrdinarySet` 的 `base` / `typedArrayPut` / `canonicalNumeric` 与 `set` 的两处分支, 依赖 P6.14 的 `OrdinarySet`; `OrdinarySet` 是包内类, PR 里 TypedArray 的入口改为上游可见的位置 (fork 经 `ClassRuntime`). 三项可各自单独成 PR; `SetMutableBindingAndTypedArraySetTest` 不用 class, 可按 Q 拆开原样用.
- test262: 目标 42 个文件 (Q41 相关的 32 个 `*-calls-putvalue-*` 含 P6.16 解锁的 `with` 版本, Q43 的 8 个 `internals/Set/key-is-*-set.js` 与 `with/set-mutable-binding-binding-deleted-with-typed-array-in-proto-chain{,-strict-mode}.js`) 用 `run262.py` 两模式 (含严格版) 100 次全部通过 (`run262-p617.txt` 在会话 scratchpad, 未保留). properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式, 16 分 50 秒): 失败登记 19854 -> 19829 个文件 (`propdiff.py`), 解锁 25, 新增失败 0, 标签变化 0, 与预期 25 相同. 分布: Q41 16 (`compound-assignment-operator-calls-putvalue-lref--v--{1,3,...,21}.js` 11, prefix / postfix increment / decrement 的 `*-calls-putvalue-lhs-newvalue--1.js` 4, `assignment-operator-calls-putvalue-lref--rval--1.js` 1), Q43 9 (`TypedArrayConstructors/internals/Set` 的 `key-is-{canonical-invalid,valid}-index-{prototype-chain,reflect}-set.js`, Number 与 BigInt 各 4; `with/set-mutable-binding-binding-deleted-with-typed-array-in-proto-chain.js`). Q42 没有 test262 用例 (`logical-assignment` 目录修前修后都全过). 证据 `regen-p617.log`, `props-before-p617.properties`, `pd617/`.
- 计时 (`bench-p617.js` 21 种形式: Q41 的全局赋值, 自增与复合赋值 (非严格 globalSet / globalInc / globalCompound, `'use strict'` 函数里 strictSet / strictInc / strictCompound, class 体里 classSet / classInc), Q42 的逻辑赋值 (局部 logicalLocal, 全局 logicalGlobal 短路与 logicalGlobalWrite 写入, `with` 块里 logicalWith 短路与 logicalWithWrite 写入), Q43 的 TypedArray 下标写入 taWrite 与以 TypedArray 为原型的对象的下标写入 taHeirWrite, 沿原型链找写入位置的 assignOwn / createDeep / createNew / index / indexNew, baseline; 进程里没有 Proxy; 修前是 3788e771a 的 Gradle 产物 (会话 scratchpad `before/`), 修后是 df2d272ed 的产物, logicalWith 另测 be87c090a; JDK 21, 每个形式单独一个进程, 修前修后交替, 9 轮全表, 可疑形式 15 轮复测). 机器被其他会话占满 (12 线程 CPU 负载 100%), 中位数之比的 A/A 在 0.78-1.17 之间, 计时脚本因此同时输出每个进程 31 轮里的最小值 (受干扰最少的一轮); 下面的数是每进程最小值之比的中位数, 括号里是中位数之比 (与 P6.16 及以前的数可比). 最小值的 A/A: 解释模式 0.94-1.01 (classInc 1.24), 编译模式 0.92-1.06 (`bench-p617-aa.txt`, `bench-p617-15-aa.txt`). 全表 9 轮 (`bench-p617.txt`): 解释模式 globalSet 1.00 (1.09), globalInc 0.91, globalCompound 1.05 (0.82), strictSet 0.96, strictInc 0.93, strictCompound 0.98, classSet 0.97, classInc 0.97 (1.17), logicalLocal 1.02, logicalGlobal 1.00, logicalGlobalWrite 0.99, logicalWith 1.00, logicalWithWrite 1.00, taWrite 1.00, taHeirWrite 1.02, assignOwn 1.00, createDeep 0.96, createNew 0.98, index 1.01, indexNew 1.01, baseline 1.00; 编译模式 globalSet 1.08, globalInc 1.14 (1.41), globalCompound 1.09, strictSet 0.83, strictInc 0.86, strictCompound 0.81, classSet 0.82, classInc 0.93, logicalLocal 1.00, logicalGlobal 1.15, logicalGlobalWrite 1.02 (1.15), logicalWith 1.24, logicalWithWrite 0.94, taWrite 1.02 (1.67), taHeirWrite 1.56 (1.49), assignOwn 1.00, createDeep 1.02, createNew 0.93, index 1.08, indexNew 1.07, baseline 1.00. 编译模式 15 轮复测 (`bench-p617-15.txt`): globalSet 1.05, globalInc 1.09 (A/A 0.95), globalCompound 1.02, logicalGlobal 1.09 (A/A 1.01; 修后生成的码与修前相同, 是噪声), logicalWith 1.22 (A/A 1.05). 最内层 `with` 作用域直接 HasBinding (be87c090a) 后 15 轮 (`bench-p617-with.txt`): 编译模式 logicalWith 1.16 (1.26), logicalWithWrite 0.90 (只解析一次, 比修前快), 解释模式 logicalWith 1.05. 中途的版本: Q42 第一版 (读写都 `bind` 后取值, 短路判断 invokestatic `ScriptRuntime.toBoolean`) 编译模式 1.9-2.4 倍, 改 `MATH:TOBOOLEAN` invokedynamic 后与修前同级; 解释器用 `SWAP` / `POP` 丢绑定时 1.17-1.36, 合并为 `CLASS_LOGICAL_BIND` 的三步后 logicalGlobal 仍 1.17 / 1.21, 加 `mayBeInWith` 后 1.00. 结论: 解释模式全部在 1.05 以内; 编译模式 Q41 的严格模式形式 0.81-0.93 (一次查找兼作 HasProperty 与写入的 base, 比修前的 `TopLevel.put` 少一层), 非严格的全局形式在 1.09 以内 (与 A/A 同量级); Q43 的 TypedArray 下标写入 1.02, taHeirWrite 1.56 是行为变化 (修后写在对象自己的普通属性上, 修前写进 TypedArray 的元素), 不可比; 只有 `with` 块里短路的逻辑赋值超过 1.1: 编译模式 1.16, 查找次数与修前相同 (HasProperty, @@unscopables 守卫, Get 各一次), 差在读取拆成 `logicalBind` 与 `boundValue` 两次运行时调用 (修前一次 `ScriptRuntime.name`), 登记附录 C Q45 (按推荐 A 保持现状先行). 修前的类在会话结束时随 scratchpad 删除, 要在轻负载下复测时按 3788e771a 重建.
- 验证: 提交 3a6597550 (登记 P6.17 与附录 C Q41-Q43 已决), c4f274399 (Q41 功能与 HOOKS.md), 7354285ee (Q42), 898e21d53 (Q42 只在可能有 `with` 作用域处单次解析), df2d272ed (Q43), 5a7c1cd3c (`SetMutableBindingAndTypedArraySetTest`, 每例 `assertWithAllModes_ES6`), 4473be46c (只含 properties), be87c090a (Q42 最内层 `with` 作用域直接 HasBinding), 本条勾选提交 (NOTES, HOOKS.md 第 1 / 8 节, 附录 C Q44 / Q45, P8 附记); `SetMutableBindingAndTypedArraySetTest` 8 例, `LogicalAssignmentTest`, `WithScopeAndProtoTest`, `ProxySetAndDeleteTest`, `ProxyInternalMethodsTest`, `ReflectKeyTest`, `IteratorProtocolFixesTest`, `HooksRegistryTest`, `ClassChainUniquenessTest` 通过; be87c090a 之后 `language/statements/with` 与 `language/expressions/logical-assignment` 两目录两模式 628 次运行, 失败的 6 次都属已登记的 3 个文件 (完成值 2, `let-block-with-newline.js`). 五模块全量 (JDK 21, `--rerun-tasks`, 含全部模块的 `spotlessCheck`, 21 分 49 秒, 与其他会话的构建同时): 149347 例 (P6.16 的 149339 加 `SetMutableBindingAndTypedArraySetTest` 8) 27 失败 21 跳过, 与 P6.16 的 `current-failures-p616.txt` 逐条相同 (含消息, 对象哈希归一后比较), 新增 0; Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 同 P6.16 (Unicode 版本相关). 钩子标记行 662 (class syntax 612, async 50; `rhino/src/main/java` 652, `tests/src` 10), 本条新增 5. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过. 证据 `full-tests-p617.log`, `current-failures-p617.txt`, `bench-p617*.txt`, `bench-p617.js`, `bench-p617-run.py` (同时输出每进程最小值), `regen-p617.log`, `props-before-p617.properties`, `pd617/`.

## P6.18 TypedArray 自己的内部方法对数字规范字符串键的规范偏差 (2026-10-30, 附录 C Q44 = A, 维护者 15:2x 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): TypedArray exotic object (ES2024 10.4.5) 的七个内部方法只有 [[Set]] 的 receiver 不是自己的情形由 P6.17 修过. 修前: `ScriptRuntime.canonicalNumericIndexString` 排除 "NaN" (上游注释 "According to tests"), `ta.NaN = 1` 新建属性; `get(String)` / `has(String)` 对不是有效下标的键落到 `super`, 再由原型链接着问; `defineOwnProperty` 对 `"1.5"` 用 `intValue()` 取整后写入下标 1, 描述符不合格时返回 false 但 `Object.defineProperty` 不看结果; `getOwnPropertyDescriptor` 只看槽, 元素没有描述符; 无参 `getIds()` 只列下标 (丢了自有字符串键), 三参 `getIds` 只列槽 (丢了下标), 入口不同结果不同; `delete` 运算符对有效下标返回 false 但严格模式不报错; `put(String)` 对无效下标不转换值; BigInt 数组写 Number 不报错 (`ScriptRuntime.toBigInt` 同时服务 `BigInt()`, 接受 Number).

### 45 个登记用例的归因

`built-ins/TypedArrayConstructors/internals` 登记的 45 个 (不含 SharedArrayBuffer 的 unsupported) 在修前用 `run262.py` 逐个跑了两模式 (含严格版, 168 次运行, 全部失败), 全部属于本项, 没有 detached buffer / resizable ArrayBuffer 功能缺失; 修后 168 次全部通过. 下表 `(2)` 表示 Number 与 BigInt 各一个.

| 文件 (internals/ 下) | 个数 | 修前的报错 | 归因 |
|---|---|---|---|
| `DefineOwnProperty/key-is-numericindex.js` (2) | 2 | 读 `getOwnPropertyDescriptor(...).value` 时 TypeError | [[GetOwnProperty]] 没有元素 |
| `DefineOwnProperty/key-is-numericindex-accessor-desc-throws.js` (2) | 2 | `Object.defineProperty` 没有报 TypeError | [[DefineOwnProperty]] 的 false 没有变成 TypeError |
| `DefineOwnProperty/key-is-numericindex-desc-not-{configurable,enumerable,writable}-throws.js` (2 × 3) | 6 | 同上 | 同上 |
| `DefineOwnProperty/key-is-not-canonical-index.js` (2) | 2 | `obj[1.0]` 不可枚举 (`verifyProperty` 经 for-in) | [[OwnPropertyKeys]]: 无参 `getIds()` 没有自有字符串键 |
| `DefineOwnProperty/non-extensible-redefine-key.js` (2) | 2 | `obj[foo]` 不可枚举 | 同上 |
| `Delete/indexed-value-ab-strict.js` (2) | 2 | 严格模式 `delete` 没有报 TypeError | [[Delete]] 有效下标为 false, 严格模式下丢了 |
| `Delete/key-is-not-minus-zero-strict.js` (2) | 2 | 同上 (`delete sample[-0]` 即下标 0) | 同上 |
| `Delete/key-is-out-of-bounds-strict.js` (2) | 2 | 同上 (用例里同样删有效下标) | 同上 |
| `Get/key-is-not-integer.js` (2) | 2 | "OrdinaryGet was called!" | [[Get]] 无效下标问了原型 |
| `Get/key-is-not-minus-zero.js` (2) | 2 | 同上 | 同上 |
| `Get/key-is-out-of-bounds.js` (2) | 2 | 同上 (`sample["-1"]`) | 同上 |
| `GetOwnProperty/index-prop-desc.js` (2) | 2 | 读 `.value` 时 TypeError | [[GetOwnProperty]] 没有元素 |
| `HasProperty/key-is-lower-than-zero.js` (2) | 2 | `Reflect.has(sample, "-1")` 为 true | [[HasProperty]] 无效下标问了原型 |
| `HasProperty/key-is-minus-zero.js` (2) | 2 | `Reflect.has(sample, "-0")` 为 true | 同上 |
| `HasProperty/key-is-not-integer.js` (2) | 2 | `"1.1"` 为 true | 同上 |
| `OwnPropertyKeys/integer-indexes.js` (2) | 2 | `Reflect.ownKeys` 没有下标 | [[OwnPropertyKeys]]: 三参 `getIds` 没有下标 |
| `OwnPropertyKeys/integer-indexes-and-string-keys.js` (2) | 2 | 同上 | 同上 |
| `OwnPropertyKeys/integer-indexes-and-string-and-symbol-keys-.js` (2) | 2 | 同上 | 同上 |
| `OwnPropertyKeys/integer-indexes-resizable-array-buffer-{auto,fixed}.js` (只有 Number) | 2 | 第一条断言 `"initial"` 就失败 | 同上; 不是 resizable 的功能缺失, 缓冲区缩小后视图越界时键为空也由 `TypedArrayKey.ids` 保证 |
| `Set/tonumber-value-throws.js` (2) | 2 | `sample["1.1"] = obj` 没有转换值 | TypedArraySetElement (10.4.5.16) 对无效下标也先转换值 |
| `Set/BigInt/number-tobigint.js` | 1 | `typedArray[0] = 1` 没有报 TypeError | ToBigInt 对 Number 报 TypeError, 上游接受 |

合计 14 + 6 + 6 + 2 + 6 + 8 + 3 = 45, 与登记数相同. 另外修后还解锁 3 个不在这 45 个里的同根因用例: `built-ins/TypedArray/out-of-bounds-behaves-like-detached.js` ([[HasProperty]]: 视图越界后原型上的 `2` 不再被问到), `built-ins/TypedArray/prototype/set/BigInt/number-tobigint.js` 与 `built-ins/TypedArrayConstructors/ctors-bigint/object-arg/number-tobigint.js` (ToBigInt).

### 做法

- 新文件 `typedarrays/TypedArrayKey`: 放在 `typedarrays` 包是为了用受保护的 `js_get` / `js_set` / `checkIndex` / `getLength`, 不再经 `ClassRuntime` 转一层. `canonical` 含 "NaN", 不改上游的 `canonicalNumericIndexString` (上游有意排除, PR 里说明); 开头用 `mayBeCanonical` 按首字符挡掉不可能的键 (数字的字符串只以数字, `-`, `I`, `N` 开头), 普通名字不再转 Number (计时一节).
- [[Get]] / [[HasProperty]]: `get(String)` / `has(String)` 用 `canonical`, 不是有效下标时直接 undefined / false. `get(int)` 本来就返回 undefined; `has` 在 Rhino 里只问自有属性, 返回 false 后 `getBase` 还会接着问原型, 所以 `hasProperty` 的 String / int 两个重载在 `getBase` 之后经 `OrdinaryHas.found`: 找到的就是对象自己时不多做事, 找到的在原型上时才看键是否可能是数字 (`mayBeCanonical`, 只看首字符) 并沿链找 TypedArray; 循环内不加判断 (P6.15 的教训: 每层判断让编译模式的 `in` 慢到 2 倍). 建过 Proxy 之后走 `OrdinaryHas.has` 的循环, 循环里多一个判断. `with` 的绑定查找 (`withValue`) 同样经 `found`.
- [[Set]]: 整数键的路径不变 (`js_set` 本来就先转换值再判断下标); `put(String)` 用 `canonical`, 无效下标 `toNumeric` 后不写入. 第一版把这一步放进 `OrdinarySet.typedArrayPut` (不加钩子行), 但 `ta.foo = v` 会多算一次规范字符串, 改回 2 行钩子.
- [[GetOwnProperty]]: `getOwnPropertyDescriptor` 覆盖, 槽没有时按元素 (`TypedArrayKey.descriptor`); 数字键不可能有槽, 不用算规范字符串.
- [[DefineOwnProperty]]: `defineOwnProperty` 第一行 `TypedArrayKey.defineOrThrow`. 拒绝时 TypeError 与不看 `checkValid` 都是有意的: 传 `checkValid = false` 的只有 `Object.freeze` / `Object.seal`, 规范是 DefinePropertyOrThrow, 上游静默. `Reflect.defineProperty` 原来靠 catch `EcmaError` 得到 false, 这样转换值的 TypeError (BigInt 数组写 Number, Symbol) 也会变成 false, 所以对 TypedArray 也走 `OwnProperty.reflect` (`OwnProperty.exotic`), 由 `TypedArrayKey.define` 返回结果. `OrdinarySet` 里 receiver 是 TypedArray (含 Proxy 没有 trap 时) 的 CreateDataProperty / {[[Value]]} 同样用它, 代替 P6.17 手写的两段.
- [[Delete]]: `delete(String)` 用 `canonical`; `deleteObjectElem` 的整数键经 `OrdinaryDelete.stays`, 严格模式代码里有效下标 TypeError (`cx` 就在手边, 不用 `Context.isCurrentContextStrict()`). 放在这里而不是 `delete(int)`: `Reflect.deleteProperty` 也走 `delete(int)`, 那里必须返回 false 不抛.
- [[OwnPropertyKeys]]: 覆盖三参 `getIds` (`TypedArrayKey.ids`: 下标在前, 其余键在后). 上游的无参 `getIds()` 保留: 没有自有键且视图没有越界时照上游只列下标, 否则交给 `SlotMapOwner.getIds()` 再到三参 (2 行钩子; 第一版删除了这个方法, for-in 与 `Object.keys` 每次都经 `startCompoundOp`, 见计时). 视图越界时没有下标 (上游对缩小后的自动长度视图算出负长度).
- ToBigInt: `TypedArrayKey.toBigInt`: ToPrimitive 后 Number 报 TypeError, 其余交给 `ScriptRuntime.toBigInt`. 只替换 TypedArray 的 3 处; `BigInt.asIntN` / `asUintN` / DataView 不在本项 (见 "未改").

### 行为变化 (宿主脚本可见, 都是规范行为)

`Object.keys` / for-in / `JSON.stringify` / `Object.values` / `Object.entries` 包含 TypedArray 上自己加的字符串键 (修前只有下标); `Reflect.ownKeys` / `Object.getOwnPropertyNames` / `Object.assign` / 对象展开 / `Object.getOwnPropertyDescriptors` 包含下标 (修前没有); `Object.getOwnPropertyDescriptor(ta, '0')` 有结果 (修前 undefined); `ta.NaN = 1` 不再新建属性, `'NaN' in ta` 为 false; `ta['1.5']` 等不再问原型; `Object.defineProperty(ta, '1.5', ...)` 与不合格的描述符报 TypeError (修前前者写入下标 1, 后者静默); `Object.freeze` / `Object.seal` 有元素的 TypedArray 报 TypeError (修前静默成功); 严格模式代码里 `delete ta[0]` 报 TypeError; BigInt 数组写 Number (`big[0] = 1`, `big.fill(1)`, `new BigInt64Array([1])`, `big.set([1])`) 报 TypeError (修前转换); 对无效下标赋值时值仍被转换 (valueOf 被调用). 下标的读写, 普通命名属性不变.

### 未改 (登记)

- `BigInt.asIntN` / `asUintN` / `DataView.prototype.setBigInt64` / `setBigUint64` 的 ToBigInt 仍接受 Number; `{ valueOf() { return null; } }` 被 `ScriptableObject.getDefaultValue` 当成非原始值 (`v != null` 判断, Java null 即 JS null), 转而调 toString: `built-ins/BigInt/{asIntN,asUintN}/bigint-tobigint-errors.js` 2 个由此失败 (报 SyntaxError). 与 TypedArray 无关, 根因也不同, 不在本卡, 登记附录 C Q46 (未先行). 同目录 `bits-toindex-wrapped-values.js` 2 个是 ToIndex, 也不是本项.
- `Array.prototype` 通用方法的 DeletePropertyOrThrow (`deleteElem` 不看结果) 用在 TypedArray 上不报错; `getBase` 的其他 Java 调用者; 见 HOOKS.md 第 8 节.

### 上游 PR 拆分边界 (P8)

- 29 行钩子 (NativeTypedArrayView 21, NativeBigIntArrayView / NativeBigInt64Array / NativeBigUint64Array 各 1, ScriptableObject 2, ScriptRuntime 1, 上游测试 `TypedArrayJavaTest` 2), 另把 P6.15 `NativeReflect.defineProperty` 的 1 条钩子行改调 `OwnProperty.exotic` (行数不变); 新文件 `TypedArrayKey`; fork 文件里的部分: `OrdinaryHas` 的 `found` 两个重载, `typedArrayBefore`, `has` 循环的判断, `withValue` 经 `found`; `OrdinaryDelete.stays`; `OwnProperty.exotic` 与 `define` 的 TypedArray 分支; `OrdinarySet` 的 `typedArrayDefine` 与改用 `TypedArrayKey.isCanonical`.
- 依赖: P6.14 的 `OrdinarySet` / `OrdinaryDelete`, P6.15 的 `OrdinaryHas` / `OwnProperty`, P6.17 的 `typedArrayPut`, 排在这三个 PR 之后. 上游还没有这些文件时, 可拆开的部分: ToBigInt (3 行钩子加 `toBigInt`, 不依赖其他部分), [[OwnPropertyKeys]] (8 行钩子加 `ids`, 不依赖其他部分), [[Get]] / [[GetOwnProperty]] / [[Delete]] 的 `delete(String)` 也只用 `TypedArrayKey`; [[HasProperty]] 与严格模式的 [[Delete]] 要 `OrdinaryHas` / `OrdinaryDelete`.
- PR 里可以少改的地方: `canonicalNumericIndexString` 只有 TypedArray 用, PR 里直接加 "NaN" 与首字符判断, 不要 `canonical`; `defineOwnProperty` 里上游的数字分支可以删 (fork 保留上游原样, 走不到); `put(String)` 的 `if (ix < 0)` 可以写成 `else`.
- `TypedArrayInternalMethodsTest` 不用 class, 可按内部方法拆开原样用.
- 要同时改的上游测试 (PR 里说明, 都是期望与规范冲突): `tests/testsrc/jstests/harmony/typedarrays.js` 的两处 `assertEquals(5, a[nan])` 改为 undefined (V8 的老用例, 上游排除 "NaN" 的注释 "According to tests" 指的就是它; test262 要求相反); `es6/TypedArrayJavaTest.allTypes` 的 BigInt 数组用 `[...].map(BigInt)` 构造 (上游 e6e7e6d76 把 BigInt 数组加进通用用例时靠 Number 转换).

### test262

- 45 个登记用例 (`run262.py`, 两模式含严格版, 168 次运行): 修前全部失败, 修后全部通过.
- 有限范围 (JDK 21, `-Dtest262properties=` 只留 `built-ins/TypedArrayConstructors`, `built-ins/TypedArray`, `built-ins/Reflect`, `built-ins/Object` 的登记) 43826 例 0 失败.
- properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式, 17 分 12 秒, 跑在 f34511cc5 上): 失败登记 19829 -> 19781 个文件, 解锁 48 (`built-ins/TypedArrayConstructors` 46, `built-ins/TypedArray` 2), 新增失败 0, 标签变化 0. 解锁数对照归因表: 45 + 上面说的 3 个. 之后的 f40fe89f3 (命名写入, `with`) 与 a65e30b9e (`canonical` 的首字符判断) 由 48 个解锁文件 180 次运行 (f40fe89f3) 与五模块全量里的 Test262SuiteTest (a65e30b9e) 覆盖. 证据 `regen-p618.log`, `props-before-p618.properties`, `pd618/`.

### 计时

`bench-p618.js` 19 种形式 (解释 `-opt -1` 与编译 `-opt 9`; TypedArray 下标的读 taRead / taReadF, 写 taWrite / taWriteF / taWriteB, `in` taIn / taInMiss, `delete` taDelete, `Object.keys` taKeys, for-in taForIn, 命名属性 taLength / taNamed / taNamedSet, 字符串下标 taStrKey, 普通对象沿原型链的 `in` inOwn / inInherited / inMiss / inIndex, baseline; 进程里没有 Proxy; JDK 21, 每个形式单独一个进程, 修前修后交替, 30 次暖机后 31 轮, 每轮 20000 次). 修前是 ff29aac47 的类 (代码同 789eaf97f, 会话 scratchpad `before/`). 计时期间 12 线程 CPU 负载 24-74%, 来源没有逐一确认. 下面的数是每进程最小值之比的中位数.

| 形式 | 解释 | 编译 |
|---|---|---|
| taRead | 1.00 | 1.03 |
| taReadF | 1.01 | 1.01 |
| taWrite | 1.00 | 0.93 |
| taWriteF | 1.01 | 1.03 |
| taWriteB | 1.02 | 1.01 |
| taIn | 0.98 | 1.00 |
| taInMiss | 0.98 | 0.95 |
| taDelete | 0.99 | 0.96 |
| taKeys | 0.99 | 0.99 |
| taForIn | 1.04 | 1.00 |
| taLength | 0.97 | 0.89 |
| taNamed | 0.96 | 0.88 |
| taNamedSet | 0.89 | 0.59 |
| taStrKey | 0.98 | 0.96 |
| inOwn | 1.00 | 1.01 |
| inInherited | 1.02 | 1.05 |
| inMiss | 0.99 | 0.93 |
| inIndex | 1.03 | 0.84 |
| baseline | 1.01 | 1.00 |

taKeys / taForIn / inInherited 是终版 b74240190 的 21 轮 (`bench-p618-rerun3.txt`), 编译模式 taLength / taNamed / taNamedSet 是 a65e30b9e 的 21 轮 (`bench-p618-rerun2.txt`), 其余是 a65e30b9e 的 9 轮全表 (`bench-p618.txt`); b74240190 只改无参 `getIds()`, 不影响这些形式. A/A (修前对修前): 9 轮全表 (`bench-p618-aa.txt`) 最小值之比 0.92-1.13, 中位数之比 0.75-1.27, 所以中位数不作判断依据; 21 轮 (`bench-p618-rerun-aa.txt`, `bench-p618-rerun3-aa.txt`) 编译模式 taLength 1.01, taForIn 1.01, taIn 1.03, taKeys 0.98, inInherited 1.01, baseline 1.00.

过程: (1) f40fe89f3 的全表编译模式 taLength 1.68, taForIn 1.27, taIn 1.19, baseline 1.21; 21 轮复测 taIn 0.95, baseline 1.00 是噪声, taLength 1.77 (44 -> 77 ns/次, A/A 1.01) 是真回归. `ta.length` 经 `get(String)`, 差别只是 `canonical` 多一层调用和一次 "NaN" 比较, 33 ns 更像 C2 内联预算的变化, 没有细查, 直接去掉了这段路径上最贵的一步: `canonical` 开头 `mayBeCanonical`, 普通名字不再 `toNumber` (修前也要转), 所以比修前还快 (a65e30b9e). (2) a65e30b9e 的全表编译模式 taKeys 1.13, taForIn 1.09, inInherited 1.11; 21 轮 taKeys 1.09, taForIn 1.10: 删除上游无参 `getIds()` 之后每次都经 `startCompoundOp`, 约 20 ns; 恢复这个方法, 加 2 行钩子后 0.99 / 1.00 (b74240190). inInherited 21 轮 1.05 (A/A 1.01), 解释模式 1.02: 找到的属性不在对象自己身上时 `found` 多一次首字符判断, 每次不到 1 ns; 属于 `in` 的继承属性, 不是 TypedArray 的形式.

结论: 硬门槛的五项 (TypedArray 下标的读, 写, `in`, `delete` 与 `Object.keys`) 两模式全部不超过 1.03, 其余形式不超过 1.05, 没有超过 1.1 的形式, 不登记待决. 修前的类在会话结束时随 scratchpad 删除, 要复测时按 ff29aac47 重建.

### 验证

- 提交: ff29aac47 (登记 P6.18 与附录 C Q44 / Q45 已决), 621f5f531 (功能与 HOOKS.md), f34511cc5 (`TypedArrayInternalMethodsTest` 17 例, 每例 `assertWithAllModes_ES6`), f40fe89f3 (命名写入只判断一次, `with` 绑定经 `found`), 1fe68d5ef (只含 properties), a65e30b9e (`canonical` 的首字符判断), b74240190 (保留上游的无参 `getIds()`), f50d26ac5 (两个上游测试改为规范的期望), 本条勾选提交 (NOTES, roadmap, 附录 C Q46, P8 附记).
- 第一次全量 (b74240190) 比 P6.17 多 4 个失败: `harmony.TypedArraysTest` 两模式 (`typedarrays.js` 的 `a[nan]`) 与 `es6.TypedArrayJavaTest` 两例 (Number 构造 BigInt 数组). 都是上游测试的期望与规范冲突, 不是实现回归, 按 AGENTS.md 第三节第 5 条改为验证规范行为 (f50d26ac5, 见上游 PR 拆分边界), 断言没有删除.
- 五模块全量 (f50d26ac5, JDK 21, `--rerun-tasks`, 含全部模块的 `spotlessCheck`, 19 分 58 秒): 149364 例 (P6.17 的 149347 加 `TypedArrayInternalMethodsTest` 17) 27 失败 21 跳过, 与 P6.17 的 `current-failures-p617.txt` 逐条相同 (含消息, 对象哈希归一后比较), 新增 0; Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 数量同 P6.17, 其中没有 TypedArray 的文件.
- 钩子标记行 691 (class syntax 641, async 50; `rhino/src/main/java` 679, `tests/src` 12), 本条新增 29; `HooksRegistryTest` 通过. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过.
- 证据 `build/upstream-sync/class-p6h-20261030/`: `full-tests-p618.log`, `current-failures-p618.txt`, `bench-p618.js`, `bench-p618-run.py`, `bench-p618.txt`, `bench-p618-aa.txt`, `bench-p618-rerun2.txt`, `bench-p618-rerun-aa.txt`, `bench-p618-rerun3.txt`, `bench-p618-rerun3-aa.txt`, `regen-p618.log`, `props-before-p618.properties`, `pd618/`.

## P6.19 ToBigInt 与 getDefaultValue 的规范偏差 (2026-10-30, 附录 C Q46 = A, 维护者 22:3x 拍板)

- 原状 (上游既有, 宿主 2026-10-24 的 jar 同样): (1) `ScriptRuntime.toBigInt(Object)` 同时服务 `BigInt()`, 接受 Number; P6.18 只把 TypedArray 的 3 处换成规范的 ToBigInt, `BigInt.asIntN(8, 1)`, `dv.setBigInt64(0, 1)` 仍转换后继续 (规范 TypeError). (2) `ScriptableObject.getDefaultValue` (OrdinaryToPrimitive, ES2024 7.1.1.1) 用 `v != null` 判断方法的结果, Rhino 的 JS null 就是 Java null, 所以 null 被当成非原始值: 接着试另一个方法, 两个方法都试过时报 TypeError "Cannot find default value for object".

### `ScriptRuntime.toBigInt` 的调用点

| 位置 | 规范操作 | 处理 |
|---|---|---|
| `NativeBigInt.js_constructorFunc` | `BigInt(value)`: ToPrimitive 后 Number 走 NumberToBigInt, 其余 ToBigInt | 保持, 这是接受 Number 的那条路径 |
| `NativeBigInt.js_asIntOrUintN` | ToBigInt (21.2.2.1 / 21.2.2.2) | 改用 `ToBigInt.of` |
| `NativeDataView.js_setBigInt` | SetViewValue 第 4 步 ToBigInt (25.3.1.5) | 改用 `ToBigInt.of` |
| `NativeBigIntArrayView.toNumeric`, `NativeBigInt64Array.js_set`, `NativeBigUint64Array.js_set` | ToBigInt | P6.18 已是规范行为, 改调 `ToBigInt.of` |
| `NativeJavaObject` 的 Java 参数转换 (目标类型 `BigInteger`) | 不是规范操作, Java 互操作 | 保持, JS 的 Number 传给 Java 的 `BigInteger` 参数必须继续可用 |
| `ScriptRuntime.toBigInt(Object)` 内部对 `String` / `CharSequence` 转调 `toBigInt(String)` | StringToBigInt | 保持 |
| `ScriptRuntime.eqBigInt`, `eqString` | IsLooselyEqual 的 StringToBigInt, 只传字符串 | 保持, 解析失败 catch 后为 false, 同规范的 undefined |
| `ScriptRuntime.compare` 的 BigInt 与字符串比较 | IsLessThan 的 StringToBigInt, 只传字符串 | 保持, 同上 |

没有其他应为 ToBigInt 却用了构造路径的调用点 (`Atomics` 不存在; TypedArray 的 `fill` / `with` / `set` 经 `toNumeric`; 字节码后端没有按名字调用 `toBigInt` 的地方).

### 做法

- 新文件 `ToBigInt`: `of(value)` 是 P6.18 `TypedArrayKey.toBigInt` 搬过来的 ToPrimitive(number) + Number 报 TypeError, 其余交给 `ScriptRuntime.toBigInt`; `of(args, index)` 取实参 (写法同 `ReflectKey.of`), 让钩子行短到放得下标记 (gjf 会把超过 100 列的行尾注释折行, 标记就断了). 放在 `org.mozilla.javascript` 包: 不是 TypedArray 的概念, `BigInt.asIntN` 调 `TypedArrayKey` 说不过去, 代价是 typedarrays 包的 4 个文件各多 1 行 import 钩子.
- `getDefaultValue`: `fun.call` 之后加一行 `if (v == null) return null;`. 上游下一行的 `if (v != null)` 保留原样 (改它要动整段缩进). 这里的 `v` 是函数调用的结果, null 只可能是 JS null; `Scriptable.NOT_FOUND` 走不到这一行 (取不到方法时 `v` 不是 `Function`, 在上面 `continue`). 属性值本身是 null (`{ valueOf: null }`) 也在上面 `continue`, 仍试另一个方法, 与规范的 IsCallable 相同.
- 没有 ToPrimitive 调用者依赖结果非 null: 逐个看过 `ScriptRuntime` 的 `toBoolean` / `toNumber` / `toBigInt` / `toNumeric` / `toString` / `add` / `eq` / `eqNumber` / `eqString` / `eqBigInt` / `compare`, `NativeDate` 的构造器与 `toJSON`, `NativeObject.fromEntries`, `ClassRuntime.toPropertyKey`, `ReflectKey.of`, V2 的 `AnyStringAdd` / `StringAnyAdd`; 都能处理 null (`toString` 给 "null", `toNumber` 给 0).
- `Symbol.toPrimitive` 路径 (`ScriptRuntime.toPrimitive` 自己调 exoticToPrim) 不经 `getDefaultValue`, 不受影响. Date 的 hint: `Date.prototype[@@toPrimitive]` 决定 hint 后调同一个 `getDefaultValue`, hint 处理不变, 结果里的 null 同样按原始值返回 (修前 `d.toString = () => null; d + ''` 得到 valueOf 的数字, 规范与修后是 "null"). `FunctionClass` hint (`realFunction`, `getCallable`) 的调用者对 null 同样走 "不是函数" 的 TypeError (上游对其他原始值也是直接返回); 只有 `valueOf` 返回 null 且 `toString` 返回函数的对象, 修前可以被当函数调用, 修后不行, 这是非规范的扩展, 不保留.
- 宿主: 唯一覆盖 `getDefaultValue` 的 `JavaProxyObject` (Kotlin, 返回类型是非空的 `Any`) 委托给 Java 对象的包装 (`NativeJavaObject` 自己的实现), 不经 `ScriptableObject.getDefaultValue`, 不受影响; 宿主 `assets/modules` 没有用到 `asIntN` / `asUintN` / `setBigInt64` / `setBigUint64`, 也没有返回 null 的 `valueOf` / `toString`.

### `bits-toindex-wrapped-values.js` 的归因

`built-ins/BigInt/{asIntN,asUintN}/bits-toindex-wrapped-values.js` 不是 ToIndex 的问题: `ScriptRuntime.toIndex` 符合规范, 用例停在 `{ toString() { return null; } }` (第 71 行): number hint 先调 `valueOf` 得到对象自身, 再调 `toString` 得到 null, 修前两个方法都没有 "原始值", 报 TypeError "Cannot find default value for object". 与 `getDefaultValue` 同一根因, `v == null` 这一行修好了它, 不需要单独的钩子, 也不需要 Q47.

### 行为变化 (宿主脚本可见, 都是规范行为)

- `BigInt.asIntN(n, x)`, `BigInt.asUintN(n, x)`, `dv.setBigInt64(i, x)`, `dv.setBigUint64(i, x)` 的 `x` 是 Number (含 Java 方法返回的数字) 或 valueOf 给出 Number 的对象时报 TypeError (修前转换); 写法要改成 `BigInt(x)`.
- `valueOf` 返回 null 的对象 (`vn`): `vn + 1` 为 1 (修前 `"[object Object]1"`), `vn + ''` 为 "null", `+vn` / `Number(vn)` 为 0 (修前 NaN), `vn < 1` 为 true (修前 false), `new Date(vn).getTime()` 为 0, `isNaN(vn)` 为 false.
- `toString` 返回 null 的对象 (`sn`): `String(sn)`, `` `${sn}` ``, `sn + ''`, `[sn].join()` 为 "null", `sn + 1` 为 1, `Number(sn)` 为 0, 作属性键时键名 "null" (修前都报 TypeError "Cannot find default value for object").
- 两个方法都有时只用先调到的那个: `{ valueOf() { return null; }, toString() { return 'S'; } } + ''` 为 "null" (修前 "S"), `String({ valueOf() { return 'V'; }, toString() { return null; } })` 为 "null" (修前 "V"). 探测脚本与修前修后的输出在证据目录 (`probe-to-primitive.js`, `probe-before.txt`, `probe-after.txt`).

### test262

- 四个登记用例 (`run262.py`, 两模式含严格版, 16 次运行): 修前全部失败, 修后全部通过.
- properties 用 JDK 17 `-DupdateTest262properties=all` 重生成 (全部目录三模式, 20 分 22 秒, 跑在 c1b732dde 上, 覆盖卡片列的 `built-ins/BigInt`, `built-ins/DataView`, `built-ins/TypedArrayConstructors`, `built-ins/Object`, `built-ins/Date`, `language/expressions` 与其余目录): 失败登记 19781 -> 19773 个文件, 解锁 8, 新增失败 0, 标签变化 0. 分布: `built-ins/BigInt` 4 (预期的 `{asIntN,asUintN}/bigint-tobigint-errors.js` 与 `bits-toindex-wrapped-values.js`), `built-ins/DataView` 2 (`prototype/{getBigInt64,getBigUint64}/toindex-byteoffset-wrapped-values.js`), `built-ins/String` 2 (`prototype/indexOf/{position-tointeger,searchstring-tostring}-wrapped-values.js`); 后 4 个不在预期里, 都是 `{ toString() { return null; } }` 这类包装值, 与 `getDefaultValue` 同一根因. 证据 `regen-p619.log`, `props-before-p619.properties`, `pd619/`.

### 上游 PR 拆分边界 (P8)

- 7 行钩子 (NativeBigInt 1, NativeDataView 2, NativeBigIntArrayView / NativeBigInt64Array / NativeBigUint64Array 各 1 行 import, ScriptableObject 1), P6.18 那三个文件的钩子行改调 `ToBigInt.of` (行数不变), 新文件 `ToBigInt`. 不依赖 fork 其他部分.
- 两项可各自单独成 PR: `getDefaultValue` 只有 1 行, 单独解锁 6 个 (`bits-toindex-wrapped-values.js` 2, DataView `toindex-byteoffset-wrapped-values.js` 2, `String.prototype.indexOf` 2); ToBigInt 随 P6.18 的 ToBigInt 部分一起; `bigint-tobigint-errors.js` 2 个要两项都在才通过.
- PR 里可以少改的地方: `if (v == null) return null;` 与上游的 `if (v != null)` 可以合成 `if (v == null || !(v instanceof Scriptable)) return v;`, 下面少一层缩进; ToBigInt 可以不要新文件, 把 `ScriptRuntime.toBigInt(Object)` 改成规范的 ToBigInt, Number 分支移到 `BigInt()` 与 `NativeJavaObject` 的 `BigInteger` 转换 (它是 public API, 由评审定; fork 不改以少碰上游行).
- `ToBigIntAndToPrimitiveTest` 只有 `propertyKeys` 一例用到 class (计算属性名), PR 里去掉那一行即可原样用. 没有与规范冲突的上游测试要改: 五模块全量失败清单与 P6.18 相同.

### 计时

`bench-p619.js` 24 种形式 (解释 `-opt -1` 与编译 `-opt 9`; 普通对象的 `+` objPlusNum / numPlusObj / objPlusObj, 字符串拼接 objConcat / concatObj / plainConcat / template, `String()` stringOf, `Number()` numberOf, 一元加 unaryPlus, 比较 objLess / objLessNum, 相等 objEq, 包装对象 boxedPlus, Date dateLess / dateMinus / dateNumber / datePlus, `BigInt.asIntN` / `asUintN`, `BigInt()` bigIntCtor, DataView dvSetBig, BigInt 数组写入 taWriteB, baseline; JDK 21, 每个形式单独一个进程, 修前修后交替, 30 次暖机后 31 轮, 每轮 20000 次). 修前是 d18f8cf92 的类 (`before/`), 修后是 c1b732dde 的类 (之后没有改 `rhino/src/main`). 9 轮全表与 9 轮 A/A 期间 12 线程 CPU 负载 32-100%, 中位数 91% (`bench-load.txt`, 每分钟采样, 43 个样本), 来源是其他会话的 Java 进程与模拟器, 没有动它们; 21 轮复测没有采样. 下面的数是每进程最小值之比的中位数, 带 `*` 的是 21 轮复测 (`bench-p619-rerun.txt`), 其余是 9 轮全表 (`bench-p619.txt`).

| 形式 | 解释 | 编译 |
|---|---|---|
| objPlusNum | 0.96 | 1.00* |
| numPlusObj | 1.00 | 1.01 |
| objPlusObj | 1.01* | 0.99 |
| objConcat | 1.02 | 0.99 |
| concatObj | 1.00* | 1.02 |
| plainConcat | 1.02 | 0.89 |
| template | 0.95 | 0.99 |
| stringOf | 0.94 | 0.96 |
| numberOf | 1.06* | 1.03 |
| unaryPlus | 1.00* | 1.02 |
| objLess | 0.92 | 1.02 |
| objLessNum | 0.76 | 1.03 |
| objEq | 1.05 | 0.95 |
| boxedPlus | 0.97 | 1.01 |
| dateLess | 0.96 | 1.01 |
| dateMinus | 0.91 | 1.02* |
| dateNumber | 1.00 | 0.84 |
| datePlus | 1.07 | 1.00* |
| asIntN | 0.85 | 1.00 |
| asUintN | 0.98* | 1.00 |
| bigIntCtor | 1.05 | 0.99 |
| dvSetBig | 0.94 | 1.00 |
| taWriteB | 1.04 | 1.00 |
| baseline | 0.98 | 1.00 |

A/A (修前对修前): 9 轮全表 (`bench-p619-aa.txt`) 最小值之比 0.87-1.20, 中位数之比 0.80-1.23, 所以 9 轮单项超过 1.1 不作判断依据; 21 轮 (`bench-p619-rerun-aa.txt`) 最小值之比 0.98-1.01.

过程: 9 轮全表里解释模式 numberOf 1.19, 编译模式 dateMinus 1.15 超过 1.1, objPlusObj 1.09, datePlus 1.08 也偏高, 负载同时在 100%. 这 8 个形式 (连同 concatObj, unaryPlus, asUintN, 编译模式 objPlusNum) 跑 21 轮, 全部回到 1.06 以内: 只有解释模式 numberOf 1.06 (同形式 A/A 1.01) 高于噪声, 在 1.1 之内, 没有再查. 修改本身只在 `fun.call` 之后多一次 null 判断, `ToBigInt.of` 比 `ScriptRuntime.toBigInt` 多一次 `instanceof`.

结论: 所有形式不超过 1.07 (表里最高是解释模式 datePlus 1.07), 没有超过 1.1 的形式, 不登记待决. 修前的类在会话结束时随 scratchpad 删除, 要复测时按 d18f8cf92 重建.

### 验证

- 提交: 9663d5f70 (登记 P6.19 与附录 C Q46 已决), 5c16594fd (ToBigInt 与 HOOKS.md), 71adeef66 (`getDefaultValue` 与 HOOKS.md), c1b732dde (`ToBigIntAndToPrimitiveTest` 23 例, 每例 `assertWithAllModes_ES6`), 09a9ba835 (只含 properties), 本条勾选提交 (NOTES, HOOKS.md, roadmap, P8 附记). ToIndex 没有单独的提交, 同根因.
- 五模块全量 (09a9ba835, JDK 21, `--rerun-tasks`, 含全部模块的 `spotlessCheck`, 39 分 21 秒, 机器负载高): 149387 例 (P6.18 的 149364 加 `ToBigIntAndToPrimitiveTest` 23) 27 失败 21 跳过, 与 P6.18 的 `current-failures-p618.txt` 逐条相同 (含消息, 对象哈希归一后比较), 新增 0; Test262SuiteTest 137526 例失败 0, 39 个 "marked as failing but it does not" 数量同 P6.18.
- 钩子标记行 698 (class syntax 648, async 50; `rhino/src/main/java` 686, `tests/src` 12), 本条新增 7; `HooksRegistryTest` 通过. 门禁 `spotlessCheck`, `git diff --check`, `generate_markdown.py --check` 通过.
- 证据 `build/upstream-sync/class-p6i-20261030/`: `full-tests-p619.log`, `current-failures-p619.txt`, `bench-p619.js`, `bench-p619-run.py`, `bench-p619.txt`, `bench-p619-aa.txt`, `bench-p619-rerun.txt`, `bench-p619-rerun-aa.txt`, `bench-load.txt`, `regen-p619.log`, `props-before-p619.properties`, `pd619/`, `probe-to-primitive.js`, `probe-to-bigint.js`, `probe-before.txt`, `probe-after.txt`.

## P7 宿主集成与真机 (2026-10-31 至 2026-11-01, 子会话 rhino-p7 / local_e819757b)

### P7.2a 宿主扩展 (附录 C Q15 = A)

- 做法: 新文件 `autojs6/HostExtensions`, 一个实例按 `WrapFactory` 持有一份 (Java 线程的 Context 用另一个工厂, 换工厂时重建). `wrapAsJavaObject(cx, 实例的顶层作用域, 适配器对象, Object.class)` 取宿主包装; `JavaSubclassObject.getJavaMember` / `hasJavaMember` 在适配器视图没有这个名字时才问它, 所以 JS 类成员与 Java 成员的路径多的只有一次 `value != NOT_FOUND` 比较.
- 函数用 `LambdaFunction` 包一层 (`typeof` 是 function, `x.attr === x.attr`, 按名字缓存在 `HostExtensions`), 调用时重新从包装取函数, 以包装为 this: 宿主的 `NativeJavaMethod` 沿 this 的原型链找能 unwrap 成声明类的对象, `attr` 声明在 `ViewPrototype`, 只有 `NativeView` 的原型上才有, 以实例为 this 会报 `msg.nonjava.method`. 结果 (与非函数的值) 经 `Wrapper.unwrap` 判断是 Java 对象本身时换成实例.
- 三个不在卡片里的决定:
  - Rhino 自己的包装 (`NativeJavaObject`, `NativeJavaList`, `NativeJavaMap`) 不算扩展. 否则 `class M extends java.util.AbstractMap` 每次查找失败都要调 `containsKey`, 进而调类里覆盖的 `entrySet`, 其中再读一个不存在的名字就无限递归; `AbstractList` 子类多出 `length` 也不是这个功能的目的.
  - Java 构造器运行期间没有扩展 (`constructed` 标记, `JavaClassInheritance.construct` 在 `newInstance` 之后置位): 宿主的 `NativeView` 构造时要读 View 属性, 不应在半成品上做; 这段时间里读不存在的名字也不会触发包装的创建.
  - `__proto__` 进 `Adapter.hides`: 宿主的 `NativeJavaObjectWithPrototype` 对它回答 `has` 为 true 并返回自己的原型, 不挡的话 `x['__proto__']` 得到宿主包装的原型.
- P5 的缺陷 (修于 2228069c9): `super.m()` 以 super 对象为 start 查找, 中间隔着 JS 类时 start 是那个类的 prototype, `JavaPrototype.get` 只认 `start == this`, 所以 `class B extends A` (`A extends java.lang.Thread`) 里 `super.getName()` 报不是函数. 去掉这个条件; 副作用是 `X.prototype.getName` 从 undefined 变成延迟函数, 以非实例为 this 调用时报不是函数. 这是 P5 `subclassOfSubclass` 没覆盖到的 (它在 A 里定义了 `run`); 反向探测 (把条件加回去) `superThroughAJavaScriptClass` 失败.
- 为什么不做 1.1 计时: 查找热路径 (`getJavaMember` 命中 Java 成员, JS 类成员命中在 `JavaPrototype` 之前) 只多一次比较; 新路径只在名字既不是 JS 成员也不是 Java 成员时走, 这类查找的结果本来就是 undefined. `NativeView` 上的未命中要走 `findViewByStringId` 遍历子树, 与普通 View 包装相同.
- 没有新钩子行, 合计仍 698. 已知限制见 `HOOKS.md` 第 8 节 "P7.2a".

- 全量对照 (P7.2a 之后): 五模块 149402 例 (149387 + 新增 15), 27 失败 21 跳过, 失败清单与 P6.19 逐条相同 (`full-tests-p7a.log`, `current-failures-p7a.txt`), 含 spotlessCheck 53 分 15 秒.

提交: fork 2228069c9 / bfb23340b / 22c1f7251 (P7.2a), 6b5d40dae (changelog); 宿主 0b9474064 (jar 与表面基线), a19e56f01 (用例与脚本), f5f76f7ba (zh-Hans changelog), 都只在本地; 文档站, 离线文档与两个插件见 P7.4.

### P7.1 jar 与换入

- 构建 (fork 22c1f7251, 其后只有 changelog 与文档提交, jar 内容不变, 全程只有这一个 jar):

```bash
JAVA_HOME=E:/.java/jdk-25.0.4.1 ./gradlew.bat :rhino-all:shadowJar --console=plain --max-workers=4 -Dorg.gradle.jvmargs="--enable-native-access=ALL-UNNAMED -Daj6.session=rhino-p7"
```

- sha256 `220cbae076af13ab900aba7761cfcf2aca3d9d5967bf827d9394b604c456adb8`, 3393229 字节; 旧 jar `21749f1a543bc33cb1896a776022beff2a840e2be2e245a171cc2707a28b6775`. 条目 1381 -> 1476: 新增 95, 删除 0, 变化 290 (类 280), 差异清单 `jar-1-diff.txt` (由 `jar_diff.py` 生成).
- 换入: 先在隔离克隆 (`git clone --depth 20 file:///D:/idea-projects/AutoJs6`, 跨盘 `--local` 报 Improper link) 替换 `libs/org-mozilla-rhino-2_0_0-SNAPSHOT.jar` 验证, 通过后复制到共享工作区, 再用 `--no-daemon` 验证一次.
- 先验: 克隆里 `:app:testAppDebugUnitTest` 6014 例 0 失败 27 跳过, `:app:assembleAppDebug` `:app:assembleInrtDebug` `:app:assembleAppDebugAndroidTest` 都成功.
- 唯一的单测差异是 `ScriptSurfaceGateTest`: `Function.prototype.caller` 受限访问器 (P2 加的, 只对 class 代码里的函数报错; 普通函数读 `f.caller` 新旧 jar 都是 undefined). 宿主基线 `tools/augment/baseline/surface-jvm.txt` 加这一行, 随 jar 同一提交. 这一行不在卡片列的 "jar, 新用例, 脚本, changelog" 之内, 但不改则宿主单测红.
- 坑: 克隆里写了 `kotlin.compiler.execution.strategy=in-process`, Kotlin 就跑在 Gradle 进程里, 宿主的 `kotlin.daemon.jvmargs=-Xmx8g` 不起作用, 堆是 `org.gradle.jvmargs` 的 4g. 两个变体并行编译, GC 抖动 225 分钟后 OOM. 改成 14g 并用 `--max-workers=1` 先编 Kotlin: 四个变体 11 分钟, 其余任务 3 分钟.

### P7.2 设备用例

- 宿主新文件: `app/src/androidTest/java/org/autojs/autojs/engine/RhinoClassSyntaxDeviceTest.kt`, `app/src/androidTest/assets/rhino/class-syntax-cases.js` 与 `class-syntax-ui-case.js` (同一份用例在 app 与 inrt 里跑), `tools/rhino/build_class_fixtures.py` 与 `tools/rhino/fixtures/`. `tools/rhino/device_rhino_check.py` 的 DEFAULT_CLASSES 加了新类, 多一个 `--inrt`.
- 用法:

```bash
py -3.12 -I -u tools/rhino/device_rhino_check.py -s SERIAL --install --class org.autojs.autojs.engine.RhinoClassSyntaxDeviceTest
```

```bash
py -3.12 -I -u tools/rhino/device_rhino_check.py -s SERIAL --inrt
```

- 结果见附录 B: 三台都是 app 14 / 14, inrt 13 / 13, 默认 Rhino 集 30 通过 1 跳过 (跳过的是 `ImagesResizeRhinoInstrumentationTest#scalarWidthAndHeightAreCatchableAndArraySizeStillWorksInSameRhinoProcess`, 与本任务无关).
- ui 用例没有天然 "返回 View 自身" 的宿主扩展: `on` 返回 EventEmitter, 真机上验证 `badge.on(...).on(...)` 的链式, `findViewById` 回到类实例, 以及 `box.label` 按 id 取子视图; 扩展函数 "返回包装自身时映射回实例" 由 JVM 单测 `JavaHostExtensionsTest` 覆盖.

#### 每个签名首次构造的耗时

`firstConstructionCost`: 每轮一个新脚本 (新的顶层作用域), 共 120 轮, 暖机后取最后 30 轮 (记忆: debug 包冷进程约需 100 次脚本暖机). 单位 ms.

| 设备 | 调度组 | 首次构造, 第 1 轮 | 首次构造, 暖机后中位数 | 第二次构造 | 另一签名首次 | 首次 `new JavaAdapter` |
|---|---|---:|---:|---:|---:|---:|
| XQ-AT72 (API 31) | PCY fg, `/foreground`, importance 125 | 198.27 | 95.14 | 0.33 | 96.24 | 110.01 |
| API 35 AVD | PCY fg, `/foreground` | 108.38 | 37.06 | 0.13 | 27.13 | 37.89 |
| API 24 AVD (legacy dx) | 读不到 PCY 与 cpuset, importance 125 | 92.42 | 52.41 | 0.15 | 49.11 | 51.59 |

class 与 `new JavaAdapter` 的首次开销相同, 第二次构造不再转 dex. 所以文档写 "手机上暖机后约 100 ms", 不再写 "相同量级".

#### Q29 核对表

每行都用 `for...of`, 数组展开, `Array.from`, 数组解构四种方式核对个数与首元素 (`hostCollections`), 三台设备与 inrt 全部通过:

| 类型 | 用例里的来源 | 可迭代的原因 |
|---|---|---|
| UiObjectCollection | `UiObjectCollection.of(nodes)` | `AndroidContextFactory.WrapFactory.wrap` 按静态类型桥成 JS 数组 |
| UiObjectCollection.EMPTY | `UiObjectCollection.Companion.getEMPTY()` | 同上 |
| NativeArray | `engines.all()`, `colors.toRgb('#102030')` | JS 数组; 模块返回集合时最常见的形态 (静态盘点 96 处) |
| Java `String[]` | `files.listDir(...)` | NativeJavaArray 经 `Array.prototype` 取 `Symbol.iterator` |
| Java `int[]` | `java.lang.reflect.Array.newInstance` | 同上 |
| Java `Object[]` | `List.toArray()` | 同上 |
| `java.util.List` | `Arrays.asList` | NativeJavaList |
| kotlin EmptyList | `CollectionsKt.emptyList()` | NativeJavaList |
| `java.util.Set` | `LinkedHashSet` | Rhino 的 Java Iterable 包装 |
| `java.util.Map` | `LinkedHashMap` | NativeJavaMap |
| `MatchingResult.matches` / `.points` | `new MatchingResult(list)` | `java.util.List` |
| `arguments`, `Set`, `Map`, `String`, `Uint8Array` | JS 内建 | 规范 |

- 反例按预期: `var [a] = {0: 1, length: 1}` 与 `[...{0: 1, length: 1}]` 报 TypeError, `Array.from` 得 1 个元素.
- 静态盘点: `assets/modules` 只剩 6 个文件, 没有数组解构; grep `"length"` 没有类数组的宿主对象; `RhinoUtils.wrap` 传静态类型, UiObjectCollection 都走桥接数组. `org.autojs.autojs.concurrent.ConcurrentArrayList` 不可迭代, 但只是 `StardustClassAliases` 里的兼容别名类, 没有模块把它返回给脚本.
- 结论: 宿主侧不需要补 `Symbol.iterator`.

#### 打包, 混淆, 加载的类

- inrt: 同一组用例在 inrt 产物里跑, 适配器类经宿主 D8 (API 24 是 legacy dx) 转换, 13 个用例在三台设备上通过.
- 混淆: 宿主 `isMinifyEnabled = false` (`app/build.gradle.kts`), 不混淆; `app/proguard-rules.pro` 的 `-keep class org.mozilla.javascript.** { *; }` 含 `autojs6` 包, slim jar 的排除项不变, `HostExtensions` 等都在 slim jar 里. 将来开混淆时这条规则够用, 不需要新规则.
- loadDex / loadJar: `extendsClassFromLoadDex` 与 `extendsClassFromLoadJar` 继承加载的类, 含 protected 成员与 `super.m()`. API 24 / 25 的 `runtime.loadJar` 走 legacy dx 1.7.0, 不接受 52 版本类文件 (`Legacy dx failed (status 1)`), 这是宿主旧 API 的既有限制, 与继承无关; 夹具的类文件版本标成 51, 文档站写明了这一点.

#### 坑

- inrt 模板 (`assets/project` 不存在) 要自己写 `project.json`; 重新打包只能删签名文件, `META-INF/services` 要留 (删了 E4X 的 `XMLLoader` 找不到, 报 `"XML" is not defined`); 要用宿主的 key 签名 (`org.autojs.permission.PLUGIN` 是 signature 级, 否则 `INSTALL_FAILED_DUPLICATE_PERMISSION`).
- debug 的 inrt 有两个 LAUNCHER (LeakCanary 的那个), `monkey` 会随机启动, 要 `am start -n` 显式启动.
- `adb logcat` 自己会给参数加引号, `-T` 的时间不能再包一层引号, 否则静默得到空结果.
- `ui.root` 在宿主里不是布局里 `id="root"` 的那个控件 (已有子视图), 用例和文档示例都改用 `id="holder"`.
- 宿主默认不把 Java 的 `Double` 转成 JS 数字: `list.get(1)` 字符串化是 `6.0`, 用例写 `Number(...)`.

### P7.3 changelog

- 宿主 zh-Hans: feature 两条 (class 语法, 继承 Java 类), improvement 两条 (解构 / 展开 / Proxy 等的规范行为, P6.19 的 BigInt / DataView 行为变化). dependency 的 Rhino 行不变: 上游快照日期没有变, 本地模块不编造版本号. 其他语言由维护者同步, `generate_markdown.py --check` 在宿主上因此报 `ar/v6.8.0/dependency: expected 48 entries, found 47` (提交前就有), 不是这次的改动.
- 共享工作区的 `.changelog/lang_zh-Hans.json` 与生成文件里有其他会话的在途改动: 暂存区用 `git apply --cached` 只放自己的补丁 (在克隆里按 HEAD 算出), 工作区用脚本加条目后重新生成, 在途改动保持未提交.
- fork 10 语 changelog: 6b5d40dae (`2026-10-31` 16 条). 校验要求各语言有相同的反引号片段; 法语与西语带重音.

### P7.4 文档

- 文档站: `api/classSyntax.md` (语法范围, 内建子类化, Java 类继承与限制, 与 JavaAdapter 的关系, 版本要求, Q35 的 set trap), 登记 `sidebar` / `toc` / `progress`, `scriptingJava` 的 JavaAdapter 节加引用, zh-Hans changelog 一条. be067ed (源) + d0b43d9 (生成物); 离线文档插件 8b6871a. 页面上的说法都在 Rhino shell 与设备上核对过, 包括 `Promise` 子类.
- 文档站 `generator\auto-generate-for-autojs6.bat --verify-offline` 过不了: 插件的 `verifyOfflineDocsStyle` 把 `javaRuntime.html` / `kotlinRuntime.html` 里的 `AutoJsJvmEntry` 判成裸 `AutoJs` 产品名 (两页来自 fee509b, 与本页无关), 这次用不带 `--verify-offline` 的 BAT 同步. 文档站的 `.python/generate_markdown.py` 同样要求 10 语一致, 按近期提交的做法只更新 zh-Hans.
- TypeScript Engine: README 一句 (Rhino 项目目标 ES2018, `class` 原样输出, 需要 6.8.0), 13924e8. Ace Editor: README 一句, 5a530f8. Rhino 声明里没有 `java`, 所以 TypeScript Engine 这句不提继承 Java 类.

## P8 上游 PR 与同步规程 (2026-11-01, 子会话 rhino-p8)

证据目录 `build/upstream-sync/class-p8-20261101/`, 预检 `build/upstream-sync/preflight-20261101.txt`.

### P8.1 定制清单核对

- 对账: `rg -n "AutoJs6: (class syntax|async)" rhino/src/main/java tests/src` 67 个文件, 修正前 698 行 (class syntax 648, async 50), 与 HOOKS.md 第 3 节逐文件一致; 第 3 节 67 个文件全部出现, 基线 24f8242cb 之后改过的上游文件没有不带钩子的. 第 4 节 59 个新文件全部存在, 基线之后新增的主源码文件全部登记, 新增的测试类全部在第 5 节. `HooksRegistryTest` 2 / `TokenUniquenessTest` 4 / `ClassChainUniquenessTest` 2 / `MessageTranslationsTest` 36 全部通过.
- 差异 1 处: `NativeReflect.getOwnPropertyDescriptor` 的钩子被 spotless 折成 3 行, 只有末行带标记, 不符合 "每一行新增代码都带标记". 改成两条短语句 (35128a051), 合计 699 (class syntax 649). `HooksRegistryTest` 查不出这一类 (它只比行数), 这一项靠 `git diff -U0` 脚本; 修正后基线之后新增的非空行 695 行全部带标记 (另 4 行在 `ClassRuntime`, 是新文件里 fork-only 钩子的标记, 登记在第 3 节).
- AGENTS.md (不入库) 修订: 第三节第 8 条与 7.1 的编号链改成实际的四条链与两个测试类 (没有 `IcodeUniquenessTest`, V2 没有编号注册表); 第四节写明 P7.1 的 JDK 25 命令; 第五节写明门禁四类, 五个模块与 P7 基线; 7.2 第 2 / 4-8 项写实际的命令, 模块, 全部测试类名 (async 的 3 个标 "P9 后补"), V2 现状 (`ClassInstructionsTest` 的指令类用例, test262 V2 模式 0 例), 重生成命令 (JDK 17, `RHINO_TEST_JAVA_VERSION=17`, `=all`); 7.5 第 6 项写明设备用例现状. 副本 `AGENTS.md` 与 `AGENTS.md.sha256` 在证据目录.

### P8.3 同步规程演练

- 固定上游 5f98a38f2 (2026-10-31), fork 7b3ddf3c1 落后 22 个提交. 预检 (`build/upstream-sync/preflight-20261101.txt`): A 13, B 8, C 0, 冲突 8 文件 21 块 366 行, 其中 6 块碰钩子. 上游未合入的 draft #2397 / #2340 不算 C 类, 登记附录 C Q49. 备份分支 `backup/before-upstream-sync-20261101-7b3ddf3c1`, 合并提交 df228f828, 翻译 f6fa15b27.
- 冲突: `Context` 链上游占了 23 (`FEATURE_JAVA_SERIALIZATION`), fork 重排为 24 / 25; `NativeArrayBuffer` 上游自带 species, fork 的 4 行与 import 钩子退役, `js_sharedConstructor` 加同样的钩子; `test262.properties` 不手工合并, 用上游版本覆盖后重生成.
- 合并之后才暴露的 3 处, 文本冲突里都看不出来:
  - 上游把实现上限检查 (`toIndexBounded`) 提到取原型之前, `built-ins/ArrayBuffer/data-allocation-after-object-creation.js` 回归. 加 `BuiltinConstruction.toIndex` 只做 ToIndex, 取原型之后再查上限, 两个构造器共 11 行钩子.
  - 上游序列化默认关, `SerializationCoverageTest` 要求每个可序列化根类带 `readObject` / `writeObject` / `readObjectNoData`, fork 的 `PrivateElements`, `PrivateNameKey`, `ClassRuntime.ClassData`, `ClassRuntime.FieldRecord`, `NativeWith` 没有, 第一遍全量 28 失败就是它. 补上策略方法, 根类数 55 -> 56.
  - 上游新增 2 个消息键 (`msg.arraybuf.notarraybuf`, `msg.arraybuf.notsharedarraybuf`), 合并后只有基础英文, 9 语翻译在 f6fa15b27, `MessageTranslationsTest` 加一组守住.
- 钩子 702 行 (class syntax 652, async 50), `HooksRegistryTest` 通过, 非空新增行全部带标记, 没有残留冲突标记.
- test262: properties 用上游版本覆盖, 去掉 class 两目录的 `~`, JDK 17 重生成 (第一遍忘了去 `~`, 没跑这两个目录, 已写进 AGENTS 7.2 第 6 项). 解锁 228 (SharedArrayBuffer 104, TypedArrayConstructors 56, DataView 39 等), 新失败 2 (JSON reviver, 上游自己也登记), class 两目录剩 2743 = T10 39 + P9 2704, 比同步前少 2 (`subclass-SharedArrayBuffer.js`). 对照在 `propdiff/`.
- 全量 (JDK 21 五模块 + spotlessCheck, df228f828): 150348 例 27 失败 21 跳过, 27 项与 P7 基线逐条同名, 新增 0 (`sync-full2.log`, `sync-failures2.txt`). f6fa15b27 只动翻译与 `MessageTranslationsTest`, 跑了门禁与 `*TypedArray*`. `generate_markdown --check`, `git diff --check` 通过.
- jar: JDK 25 shadowJar, 3465374 字节, sha256 `3f7c0a605f642f38edf357a45f060fd20fff142abdd67af02507068fa27c3402`. 对宿主现用 jar (a5049a70, 7b3ddf3c1 + Q205 补丁): 条目 1477 -> 1522, 新增 46 个类 (V2 指令类, `JavaSerializationPolicy` 等), 删除 1 个, 改动 340 (`jar-diff.txt`). 含 tools/debugger, xml, 13 个 Messages, services 与 JLine JNI. **没有换入宿主**, 留给 P9.7. 删除的那 1 个是 `ContinuationError`: Q205 补丁 (api-coverage Q223) 还没进 fork, 现在 fork 合并已结束, 可以落地; 落地之前从 fork 重建的 jar 换入宿主会编译失败.
- 微基准 (`BENCHMARK=ClassBenchmark`, JDK 21, df228f828 的构建, 8 分 51 秒, `bench-class.txt`), class 对 function + prototype: 方法调用 解释 289.0 ± 29.9 对 322.1 ± 104.4 (-10.3%), 编译 26.93 ± 0.66 对 27.79 ± 2.11 (-3.1%), 10% 硬门槛通过; super 方法调用 解释 -9.2%, 编译 -15.1%; 实例化 解释 +0.3%, 编译 98.0 ± 11.5 对 79.3 ± 3.9 (+23.6%); 派生类实例化 解释 +9.8%, 编译 +3.2%. 只有编译模式实例化超过 20%. 合并前后 jar 交替 5 轮 (`bench-ab.txt`, bench-interleaved, 进程内 class 与 function 交替): 编译模式 classNew 265.5 -> 255.1 us (0.96), functionNew 196.8 -> 225.3, 解释模式 1263.5 -> 1116.5 (0.88), 派生类 1.02 / 0.75, 方法调用 0.94 / 0.98. 合并没有变慢, 差距在合并之前就有 (class / function 比值修前 1.35, 修后 1.13). 登记附录 C Q51, 复测放到 P9.4.
- 规程修订 (AGENTS.md 不入库, 副本与 sha256 已刷新): 7.2 第 6 项写明 `RHINO_TEST_JAVA_VERSION=17` 与先去 class 两目录的 `~`. 第三节第 9 条之外, 第二节 "本地化" 这条在合并时容易漏, 7.2 第 7 项只说了同名键, 演练时靠重新看上游 diff 才发现新键; 这一项加进 7.2 第 7 项: 用 `git diff <合并基线> <上游> -- Messages.properties` 列新键.

### P8.2 上游分支与 PR 文案

- 克隆 `E:/.cache/aj6-rhino-upstream-p8` (已删除, 见本节末), 9 个 `p8/*` 分支都基于上游 5f98a38f2, 身份是 noreply 邮箱. 备份 `build/upstream-sync/class-p8-20261101/p8-branches.bundle` (176 KB, 以 5f98a38f2 为前提, `git bundle verify` 通过), `patches/<分支>/` (1 MB), 清单 `p8-branches.txt`, PR 文案草稿 `UPSTREAM-PRS.md`.
- 基线 5f98a38f2: 183189 例 8 失败 20 跳过 (`branches/baseline-*`), spotless 通过. 8 个失败都是本机环境: `JLineConsoleTest.barePrintlnWritesOnlyLineSeparator` 1, `SourceMapSpecSuiteTest` missing-suite 1 (子模块没初始化), `built-ins/Function/prototype/toString/line-terminator-normalisation-LF.js` 6 (克隆的 test262 是 CRLF 检出). 分支的 properties 都去掉了这个 CRLF 用例, 所以与上游版本的差异只有该分支自己的变化.
- 跑法 (`-DupdateTest262properties=all` 一次得到全量与 properties): `RHINO_TEST_JAVA_VERSION=17`, JDK 21, `:rhino:test :rhino-xml:test :rhino-engine:test :rhino-tools:test :tests:test --continue --no-daemon`, 然后 `spotlessCheck`. 候选的例数比基线多是新增的测试类, 开了更新开关的例数比不开时多 (登记为失败的用例也跑). 主线的全量在 55dcd35f4 上跑, 不开更新开关, 对入库的 properties 核对.

| 候选 | 分支 | 提交 | 全量 (例 / 失败 / 跳过) | spotless | 依赖 | 解锁的 test262 (文件) |
|---|---|---|---|---|---|---|
| 主线 class | `p8/class-mainline` | 04616a8b0, a34cb0327, 8189dc37c, 063465ea9, 55dcd35f4 | 150007 / 6 / 20 | 过 | 无 | 6909 (class 两目录 5679), 新失败 0 |
| P6.19 Q46 ToPrimitive, ToBigInt | `p8/to-bigint-to-primitive` | a06975d32, 5aef41cd1, properties 5e151d4dc | 183212 / 8 / 20 | 过 | 无 | 11, 新失败 0 |
| Q27 Reflect ToPropertyKey | `p8/reflect-property-keys` | 6b328f166, properties 336f902e3 | 183195 / 8 / 20 | 过 | 无 | 5, 新失败 0 |
| P6.14 Proxy [[Set]] / [[Delete]] | `p8/proxy-set-delete` | 5a5d13014, properties 03eab332b | 183207 / 8 / 20 | 过 | `p8/reflect-property-keys` | 48 (含上一行 5), 新失败 0 |
| P6.11 Set-like, fromEntries | `p8/set-likes-from-entries` | bd294c884, properties 8eba905a2 | 183195 / 8 / 20 | 过 | 无 | 2, 新失败 0 |
| P6.8 编译模式 home object, 数字被调用者 | `p8/compiled-home-object-number-callee` | 1da35d516 | 183192 / 8 / 20 | 过 | 无 | 0 |
| Q30 解构默认值 | `p8/destructuring-default-target` | 4b7072e71, properties bcb1e3089 | 183192 / 8 / 20 | 过 | 无 | 5, 新失败 0 |
| Q18 `set: undefined` | `p8/undefined-setter` | e349c471c, properties bee3835d9 | 183191 / 17 / 20 | 过 | P6.7 (续做) | 15, **新失败 3** |
| P6.7 编译模式块内 `super` | `p8/compiled-super-in-block` | 71a477e73 | 183191 / 8 / 20 | 过 | 无 | 0 |

- 主线的 6 个失败: JLine 1, missing-suite 1, CRLF 用例 4 (不开更新开关时它跑 4 种组合). 除此之外 test262 与入库的 properties 完全一致. class 两目录剩 2747 (`expressions/class` 1367 / 4059, `statements/class` 1380 / 4367), 其中 1913 要 async 函数或异步迭代, 不在这个 PR 里; fork 同步后是 2743, 差的是主线没带的通用修复.
- 7 个候选的 8 个失败与基线逐条同名. `undefined-setter` 多 9 个 = 3 个文件 × 3 种模式: `logical-assignment/lgcl-{and,or,nullish}-assignment-operator-no-set.js` (严格). 用例是 `obj.prop &&= 1`, 属性只有 getter 且 `set: undefined`, 规范要求短路不写回. 上游的逻辑赋值不短路, 总是写回, 之前靠 "写入被悄悄忽略" 碰巧通过, Q18 修好后写回抛 TypeError. fork 里 P6.7 同时修了这两件事, 所以 fork 没有这个现象, 只有拆开才暴露. 这 3 个已登记进该分支的 properties, PR 文案写明了, 并标注先别单独开: 先做续做的 P6.7, 把这个分支 rebase 上去.
- `Update test262.properties` 提交是全量生成的结果去掉 CRLF 用例, 没有在该提交上再跑一遍 (文本上与生成结果只差 CRLF 用例那 1 行与目录计数). `proxy-set-delete` 为了排在 `reflect-property-keys` 的 properties 提交之后 rebase 过, fd96ddc7d -> 5a5d13014, 全量是在 fd96ddc7d 上跑的, 两者只差 `test262.properties`.
- 微基准 (`BENCHMARK=ClassBenchmark`, JDK 21, 55dcd35f4, `branches/class-mainline-bench.txt`), class 对 function + prototype: `super` 调用 解释 547.4 ± 52.6 对 638.4 ± 46.8 (-14.2%), 编译 60.2 ± 9.5 对 78.4 ± 14.2 (-23.2%); 实例化 解释 342.2 ± 71.6 对 284.7 ± 17.0 (+20.2%), 编译 85.4 ± 4.2 对 78.1 ± 3.9 (+9.4%); 派生类实例化 解释 582.1 ± 99.3 对 598.3 ± 89.9 (-2.7%), 编译 165.0 ± 35.7 对 166.7 ± 16.0 (-1.0%). 第一遍的方法调用受干扰 (解释 587.3 ± 198.2, 编译 40.1 ± 44.6, 同机有其他会话在构建), 这组单独重跑 (`class-mainline-bench-call.txt`): 解释 328.7 ± 42.1 对 326.9 ± 31.2 (+0.5%), 编译 31.07 ± 1.66 对 34.66 ± 1.23 (-10.4%). 编译模式实例化在主线上是 +9.4%, fork 上 +23.6% (Q51), 解释模式反过来 (+20.2% 对 +0.3%), 同一处两次测量相差这么多, 说明这个基准的实例化噪声不小, Q51 按原计划到 P9.4 用交替方式复测. PR 文案原来引用的是 P2 时 fork 的数字, 已换成这一组.
- 这一轮之外的变化: `246901d27` (api-coverage 会话) 已把 Q205 补丁 (`Context.resumeContinuationWithError`) 落进 fork, 所以 P8.3 里 "换入前要先落补丁" 这一条满足了. 但证据里的 jar `3f7c0a60` 是补丁之前构建的, P9.7 换入时要重新构建, 不能用它.
- 2026-11-02 维护者决定: 不向上游 (mozilla/rhino) 提交任何 PR, 只操作 SuperMonster003/Rhino-For-AutoJs6. 因此 D6 改定, P8.2 的推送, draft PR 与续做候选取消, P9.8 取消, Q49 已决. 这一节的分支没有推送到任何远端, 也没有改 fork; 它们的修复 fork 本来就有, 不用移回. 克隆已删除, 分支留在证据目录的 bundle 里 (前提提交 5f98a38f2 在 fork 的历史里, 在 fork 上 `git bundle verify` 通过), PR 文案从 docs 移到证据目录. 上游仍是同步来源, `AGENTS.md` 第七节的同步规程不变. 前面各节的 "上游 PR 拆分边界" 只作历史记录.

## Q51 剖析: 编译模式实例化 class 对 function (2026-11-02, 子会话 rhino-q51, 附录 C Q51 = B)

结论: 不改运行时代码. P8.3 的 +23.6% 是单 fork 对比的噪声, 交替测量四组的中位数差是 -1.4% 到 +9.1%, 每轮比值中位 +3.4% 到 +11.6%, 都在 20% 登记线以内, 机器安静时分不出差别; class 路径没有专属热点; 两个候选改法都测不出收益. 证据在 `build/upstream-sync/class-q51-20261102/` (git 忽略目录).

### 现象为什么不可信

P8.3 `bench-class.txt` 里 classNew 98.00 ± 11.45, functionNew 79.27 ± 3.86. 单个 fork 内部很稳 (classNew 95.2-102.9, functionNew 78.1-80.6), JMH 报的误差只算 fork 内部, 看起来可信. 但 `:benchmarks:jmh` 每项只有一个 fork, 这两项相隔约 4 分钟先后跑, `bench-load.txt` 是空的, 当时的负载没有记录. 本节同一构建上 classNew 的 fork 在 85.0-112.7 之间, functionNew 在 80.4-105.6 之间 (不含被干扰的轮次), 98.0 在 class 的范围中段, 79.3 比 function 最低的 fork 略低, 单次取到这样一对并不意外. 主线分支 +9.4%, P2 +2.0%, 各次单跑的数字相差这么大也是同一个原因.

### 复现: 交替 fork

JDK 21, 构建 dc071fea4 (`jmh-pre-dc071fea4.jar`), 每轮 class 与 function 各一个 fork, fork 参数与 `:benchmarks:jmh` 相同 (5 s × 4 预热, 2 s × 5 测量), 隔轮反序. us/op, 比值是 class / function:

| 目录 | 轮数 | 负载 min / 中位 / max | classNew | functionNew | 中位数差 | 每轮比值 |
| --- | --- | --- | --- | --- | --- | --- |
| `ab-pre/` | 5 | 17 / 39.5 / 73 | 93.13 | 85.38 | +9.1% | 1.116 1.212 1.038 1.137 1.074, 中位 +11.6% |
| `ab-exp/` | 5 | 11 / 31.5 / 67 | 85.87 | 81.84 | +4.9% | 1.044 1.111 1.060 1.057 1.049, 中位 +5.7% |
| `ab-final/` | 10 | 19 / 65.5 / 100 | 作废 | 作废 | - | 前 4 轮 1.028 1.105 1.110 1.159; 后 6 轮 0.54-1.57 |
| `ab-quiet/` | 5 | 18 / 37 / 73 | 85.38 | 86.55 | -1.4% | 1.034 0.946 0.981 1.054 1.047, 中位 +3.4% |

`ab-final/` 中途 aj6-q50 的 3 台模拟器与 Gradle 占满 CPU (负载 100%, 个别 fork 432 us), 只有前 4 轮可用, 中位 +10.8%.
`ab-quiet/` 是最干净的一组: 没有其他构建与模拟器在跑 (负载读数含采样用的 powershell 本身), classNew 85.38 ± 4.6, functionNew 86.55 ± 5.4, functionExprNew 86.87 ± 7.0, strictFunctionExprNew 88.87 ± 5.1, 四项都在彼此的误差之内. `ab-pre/` 与 `ab-final/` 测量时 aj6-q50 在跑构建或模拟器.

### 定位

- 分配 (`-prof gc`, 没有噪声): classNew 与 functionExprNew 都是每次 `new` 248 字节, functionNew 224 字节. 差的 24 字节是 `BodyCodegen.visitStandardNew` (`BodyCodegen.java:2950`) 的 `Object[2]` 实参数组, class 没有多分配任何对象.
- 路径: `Codegen.java:392` 只把 `FUNCTION_STATEMENT` 收进 direct call, `new PointF(i, 1)` 走 `BodyCodegen.visitOptimizedCall` (`BodyCodegen.java:2960`). class 构造器是函数表达式 (`ClassParser.java:766`), 与所有函数表达式一样走 `visitStandardNew` -> `ScriptRuntime.newObject` (`ScriptRuntime.java:3601`) -> `JSFunction.construct`: `:190` 建 this, `:193` 经 `MHJSFunctionCode.execute` (非常量 MethodHandle) 进函数体. 这条路径不是 class 专属的. 为此 `ClassBenchmark` 新增 `functionExprNew` / `strictFunctionExprNew` 作对照.
- JFR (`jfr-pre/*.summary.txt`, 取测量段样本, 负载下的相对占比): classNew 473 个样本里 `ClassRuntime.*` 0 个, class 专属的 `checkConstructorCall` (`ClassRuntime.java:763`, 由 `ClassLowering.java:155` 插入) 采不到. classNew 的 78.4% 在 `ScriptRuntime.newObject`, 其中 `JSFunction.construct:193` 49.0%, `:190` 29.2%. 热点分布与 functionExprNew, strictFunctionExprNew 相同: `Context.getCurrentContext` 分别 37.2% / 36.3% / 35.3% (functionNew 5.0%), 来自 `SlotMapOwner.createSlotMap:331` 与 `Context.isCurrentContextStrict:3044` (`ScriptableObject.put:243`).
- 分解 (`ab-pre/` 中位数): functionNew 85.4 -> functionExprNew 89.9 (无 direct call, +5.3%) -> strictFunctionExprNew 88.6 (严格模式, -1.4%) -> classNew 93.1 (+5.1%). 每一步都小于这组的 fork 误差 (中位 ±6 到 ±18), 而且安静时 (`ab-quiet/`) 这个顺序不成立, class 反而最低, 所以这个分解不能当结论, 不能再往下拆到行.

### 两个候选改法 (实验, 没有入库)

都与修前 jar 同轮交替 (`ab-exp/`, us/op), 补丁与 jar 在证据目录:

| 改法 | 改动 | classNew | 对修前 | 分配 |
| --- | --- | --- | --- | --- |
| 修前 | - | 85.87 ± 4.6 | - | 248 |
| A `exp-a.patch`: `BuiltinConstruction.createFromConstructor` 用手上的 `cx` 选空属性表, 省掉 JFR 里占 25% 的 ThreadLocal 查询 | 4 个文件 17 行 | 84.97 ± 8.8 | -1.1% | 248 |
| B `exp-b.patch`: 基类构造器进 direct call (派生类与 rest 参数除外) | 3 个文件 24 行 | 86.38 ± 5.0 | +0.6% | 224 |
| functionNew (参照) | - | 81.84 ± 4.8 | -4.7% | 224 |

- A 拿掉那次查询后时间不变, 说明 JFR 的 25% 是归因偏差, 这里的 `ThreadLocal.get` 占比不能当真开销看. functionNew 里同样的查询只占约 2%, 也是同一现象.
- B 确实生效 (`-Drhino.debugDirectCalls=true` 打出 fast NEW, 分配与 function 相同, 不带 `new` 调用仍抛 TypeError), 但时间不变. 它还要给类构造器打开 `Optimizer` 的参数类型推断和新快路径, 不值得. 回归用例草稿 `ClassDirectCallTest.java.txt` 留在证据目录, 以后要做时可用.
- 两个都不入库: 差距已在 20% 内, 改了也测不出变化. 卡片的 "修后复测" 与第 (2) (3) 项回归因此不适用.

宿主在 ART 上走解释模式, 这些都不影响宿主; 解释模式实例化差距 P8.3 是 +0.3%.

### 留下的东西

- `ClassBenchmark` 的 `functionExprNew` / `strictFunctionExprNew`: 没有 direct call 的对照.
- `.python/jmh_alternate.py`: 交替 fork 并汇总中位数与每轮比值, 可比较不同构建的 jar. `AGENTS.md` 7.2 第 8 项 (不入库, 副本与 sha256 在证据目录) 改为超过 20% 时先用它复核再登记. P9.4 复测用它.
- 附录 C Q52: 剖析时发现的上游缺陷, 编译模式 direct call 不建 rest 数组 (`rest-direct-call.js` / `.txt`). B 因此排除了 rest 参数.

### 验证

`:rhino:test --tests "org.mozilla.javascript.tests.classsyntax.*"` 26 个类 353 例 0 失败 (`classsyntax-test.log`), `:benchmarks:spotlessCheck` 与 `git diff --check` 通过. 运行时代码没有改动, 按卡片不跑 test262 与全量, `HOOKS.md` 不变, 没有用户可感知的变化, 不写 changelog.

## P9 fork (2026-11-02, 子会话 rhino-p9a)

P9.0 - P9.4 与 Q53 / Q5 / Q6 / Q7 的 fork 侧. 宿主部分 (P9.5 - P9.7) 不在这张卡.

### 落地方式 (T7)

- async 函数对编译器就是生成器: `IRFactory.transformFunction` 入口由 `AsyncLowering.prepare` 把函数设为 ES6 生成器并要求 activation (解析期仍不是生成器, `yield` 的判定不受影响). 此前先记下 `fn.isAsyncGenerator`.
- `await x` 的 IR 是 `Token.YIELD(Token.CLASS[ClassOp.AWAIT](x))`. `ClassOp.AWAIT` 在运行时包成 `AsyncRuntime.Await` (继承 `AsyncTracker.Pending`, 带行号); `AsyncRuntime.start` 取代生成器对象的创建.
- `JSDescriptor.asyncKind()`: 0 / `ASYNC_FUNCTION` / `ASYNC_GENERATOR`, 按 `AsyncRuntime.KIND_MASK` 取; 位 `OWN_NAME` 表示命名函数表达式 (见下). 两种 async 的 `isES6Generator` 都为 true.
- 非生成器 async 函数的参数初始化在 GENERATOR 之后 (`AsyncLowering.paramsIntoBody`), 参数错误 reject promise; async 生成器保持同步抛出.
- 驱动 `AsyncFunctionDriver.run(cx, op, value)`: 调 `resumeGenerator`; `GeneratorClosedException` / StopIteration -> `returned`; JavaScriptException / RhinoException -> `threw` (`AsyncRuntime.thrown` 取抛出值, `wrapException` 不接受 JavaScriptException); `Await` -> PromiseResolve 后 `NativePromise.react`, PromiseResolve 抛错时不挂起, 直接 throw 回函数体; 其他结果 -> `yielded`. 微任务里恢复要在顶层调用内 (`AsyncRuntime.inTopCall`).
- `NativeAsyncGenerator`: 按 ES2024 的请求队列 (SUSPENDED_START / SUSPENDED_YIELD / EXECUTING / DRAINING_QUEUE / COMPLETED). `yield v` 降为 `YIELD(YIELD(AWAIT(v)))`, `return v` 降为 `RETURN(YIELD(AWAIT(v)))`, `yield*` 不包 await, 委托状态机在 Java 里 (`delegateStep` / `delegateResult` / `delegateCloseForThrow`).
- `for await`: `OPEN(iterable); while (STEP(await NEXT)) { head = VALUE; body }`, 外包 `BindingLowering.closing`: `try {...} catch { await CLOSE_QUIET; rethrow } finally { CLOSE_CHECK(await CLOSE) }`. LOCAL_BLOCK 存 `ForAwait.Record`. `Await.skipped` (`ForAwait.NOTHING`, 不产生 tick) 与 `Await.quiet` (`ForAwait.Quiet`, 忽略 rejection) 服务 AsyncIteratorClose.
- 内建对象懒创建: `AsyncRuntime.intrinsic(cx, scope, tag)`, 存在 `top.associateValue`; `AsyncRuntime.hide` 删掉 ClassDescriptor 定义在 scope 上的键.
- 命名 async 函数表达式的名字绑定不走 SETNAME, 由 `NativeCall` 构造时定义 `READONLY | PERMANENT` 属性 (宽松模式赋值静默, 严格模式 TypeError; 普通 const 总是抛所以不能用).
- 参数里的直接 eval: `AsyncLowering.evalInParameters` 为真时强制 `BindingLowering.ParamScope` 生成 with 作用域, `AsyncRuntime.checkEvalInParameters` 在 `evalSpecial` 里解析代码, var 与参数同名抛 SyntaxError.

### 早期错误的取舍

"拒绝更多程序" 的早期错误只对 async 函数 / for await 生效, 避免破坏用户旧脚本, 普通函数的同类推广登记 Q54 (带解锁例数). "接受更多程序" 或纯缺陷修复直接通用 (for 头部 cover grammar, 字面量里的 in, Promise 修复, Proxy toString, builtinTag; `of` 带转义拒绝这条无实际风险也通用).

### 跑 test262 时查出的上游缺陷 (不改语义, fork 现在修)

- `BodyCodegen`: 生成器从不 `popExceptionInfo`, 外层 try 到 catch 时 `removeHandler` 落在已结束的内层 try 上, 外层 catch 的异常表项根本没生成: 编译模式下普通生成器的嵌套 try 也接不到内层重抛的异常. 改为总是弹出. 回归: 下面的测试类.
- `BodyCodegen`: 对象字面量的 `savedHomeObjectLocal` 与 `visitOptimizedCall` NEW 分支的 `thisObjLocal` 不释放, 生成器保存局部变量时遇到 TOP 类型, VerifyError `bad local variable type`.
- `NativePromise`: `"rejected"` 状态字面量多一个空格; `resolveWith` 的 then getter 抛错要 reject; all / race / any 在取迭代器前先 GetPromiseResolve.
- `BaseFunction.js_toString`: 可调用 Proxy 走 native 形态; `ScriptRuntime.defaultObjectToString` 的 builtinTag: GeneratorFunction -> Function.

### 给宿主卡的结论 (P9.5 - P9.7)

- await 宿主 promise.js 的 Promise 按 thenable 走; await Java Future: 没有 `then`, 直接得到对象本身.
- `NativePromise` 的 reaction 排到 resolve 所在 Context 的微任务队列, 宿主从其他线程 resolve 时要注意.
- 宿主回调经 `JSFunction.call` 的顶层调用不排空微任务, 只有 `JSScript.exec` 在无顶层调用时 `processMicrotasks`, 所以 Loopers 每个宏任务后都要调.
- `yield*` 的驱动器层 await 不计入 `AsyncTracker`. Java 错误 (StackOverflowError 等) 不转 rejection.
- async 函数体里捕获 continuation (`Context.captureContinuation`, 宿主的 `continuation.await`): 同步段与微任务里都抛 `IllegalStateException` ("Cannot capture continuation from JavaScript code not called directly by ..."), 因为函数体经 Java 驱动器恢复, 中间隔着 Java 帧; 这是 Java 异常, 不转 rejection, 在微任务里会从 `processMicrotasks` 穿出 (探针 2026-11-02, 解释模式). D15 的两个互操作方向不受影响: `continuation.await(asyncFn())` 在顶层等返回的 Promise, 函数内用 `await`. P9.6 要有用例, 文档站写明 "async 函数内用 await, 不用 continuation".

### 进度

- 2026-11-02 实现: test262 async 相关 7278 个文件 (两模式) 的失败 2854 -> 1140 -> 686 -> 589 -> 544 -> 510 -> 465, 其中范围内 (ROADMAP 1.4) 清零, 剩下的是 dynamic-import, ShadowRealm, Keyed 提案与 P9 之前就失败的普通函数用例.
- 2026-11-02 验收: 数字见 ROADMAP P9.4. 提交: 7532077bf (实现, 测试, HOOKS), 5e200bd4e (10 语 changelog), f8156b5c3 (properties), b753ea90b (上游用例改严格模式, 基准).

### 跑验收时的几点

- 重生成 properties 时 `built-ins/AsyncIteratorPrototype/Symbol.asyncDispose` 9 个文件报 FAILED, `BUILD FAILED`: 这是更新模式的正常结果, 这些文件原来在 `~` 目录下, 属于 T10, 新 properties 已按目录汇总登记.
- `~` 目录: 重生成不跑整目录排除的目录, 先去掉 11 个 async 目录的 `~` 才有结果 (列表见 ROADMAP 附录 E, `AGENTS.md` 7.2 第 6 项已改).
- 暂存脚本跑全库 (不是 `Test262SuiteTest`) 会卡在没有超时保护的慢用例上, 回归判据用官方的重生成加 `propdiff.py`.
- `new Function` 的源码改为规范形式之后, 动态函数体里的行号比原来多 2, 与 V8 相同; 全量回归没有用例依赖旧行号.
- 宽松模式的 `for ({ eval = 0 } of [{}])` 是合法写法, 严格模式才是 SyntaxError; 上游 `ObjIdInitSimpleStrictForOf` 没开严格模式, 见 ROADMAP P9.4.

## Q55 / Q56 (2026-11-02, 子会话 rhino-q55)

提交: 4e2c469ca (回填 Q54 / Q55 / Q56), 98b17b641 (Q55), f68dd19af (Q56 / Q57), 247b73463 (10 语 changelog), 452809052 (properties), c04ebdea9 (两个上游测试的断言). 验收数字见 ROADMAP 附录 A "基线 Q55 / Q56" 与附录 C Q55 / Q56. 证据 `build/upstream-sync/class-q55-20261102/`.

### Q55 的改写方式

- `OptionalChain` (新文件) 在 IRFactory 把整条链改写为 `CLASS[OPTIONAL_CHAIN](head, rest, short)`: head 是 `?.` 之前的值, 存进一个 local, rest 是后面整段 (读 local), short 是短路值 (undefined, delete 时 true). `?.()` 的 head 存 LookupResult, rest 的 callee 是 `CLASS[OPTIONAL_CALLEE]`. Parser 用 AST 的 int 属性 `Node.OPTIONAL_CHAINING` 标出真正的 `?.`, QUESTION_DOT 类型仍表示 "在链里" (赋值目标判断要用).
- 最外层成员先到 `IRFactory.transform`, `lower` 再按普通成员转换它. 每个成员经 `target` 取目标: 目标还是链的成员就接着转换, 然后把自己的类型改回 GETPROP / GETELEM / DOT; 自己是真正的 `?.` 就记一个 Point, 把 local 的读取交给成员. 成员对目标做的事 (super, 私有名, 展开实参) 不变, 所以 `a?.b.#c`, `super.m?.()`, `f?.(...args)` 不用单独处理. 上游留下的 `*_OPTIONAL` icode 与 `*Optional` 运行时方法不再被 IR 用到, 为减少合并冲突保留.
- `lower` 从内到外把 Point 包在 rest 外面, 所以 `a?.b?.c` 是两层, 内层的 local 只在外层没有短路时才写.
- `delete a?.b.c`: 先剥括号, `lower` 里把最外层成员包成 DELPROP, 短路值是 true. 括号打断链: `(a?.b).c` 里 `a?.b` 是完整的一条链, `.c` 是普通成员, undefined 时 TypeError.
- `(a?.b)()` 这样的 callee 是括号里的一条链: `generateCallFunAndThis` 与 `generateLookupResult` 的 default 分支交给 `ClassInterpreter.callee` / `ClassBodyCodegen.callee`, 链的结果留成 LookupResult, this 保留, short 也要补成 LookupResult.
- `?.()` 的 head 用 `generateCallFunAndThis` 的查找结果, 所以 `a.b?.()` 的 this 是 a, `missing?.()` 仍是 ReferenceError (查找时报), `eval?.()` 不是 direct eval. 非可调用到 `getCallable` 才报错, 在实参之后, 与普通调用相同.
- E4X: `..` 与 `.()` 不属于规范的可选链, 是链的终点. `propertyAccess` 的 `if (isOptionalChain && tt != Token.DOTDOT)` 避免 `..` 丢掉后代标志; 上游在 `?.@x` 上类型转换崩溃, `XmlMemberGet` 分支修掉了.

### 三个后端

- 解释: `ClassInterpreter.optionalChain` 生成 head, `CLASS_OPTIONAL` (或 `CLASS_OPTIONAL_CALLEE`, 只有 reg-index 前缀, 没有操作数字节) 存 local, `IF_NULL_UNDEF` 判断, rest, GOTO, short, `LOCAL_CLEAR`. `CLASS_OPTIONAL_CALLEE` 把 LookupResult 里的 NOT_FOUND 转成 undefined (`ClassRuntime.optionalCallee`).
- 编译: `ClassBodyCodegen.optionalChain` 同样的结构. local 用 `BodyCodegen.newChainLocal` 在 head 求值之后才分配, 因为 head 里可能 yield, `generateSaveLocals` 只保存占用中的 local; `releaseChainLocal` 在 rest 之后释放.
- V2: `interpreterv2/instruction/ClassOptional` (`slot`, `callee`) 一个指令类, `ClassInstructionsTest` 按指令类覆盖 (上游没有 IR 到 V2 的编译器).

### Q56 / Q57

- `Parser.function` 只差一行: `&& !suspends`, async 与生成器声明不登记 Annex B 候选. `defineFunctionSymbol` 本来就给它们块级的 LET 绑定, 所以不用改 IR. 普通函数不动.
- 普通生成器声明同样被提升 (Q57), 按推荐一并改块级, 已先行, 解锁 `language/statements/switch/scope-lex-generator.js` 1 例.

### 没解锁的用例

- `language/expressions/optional-chaining` 0 / 38, 登记的 6 个文件全部解锁. ROADMAP 里提到的 `member-expression.js` 本来就不在 properties 登记里. 另外解锁 `assignmenttargettype/parenthesized-optionalexpression.js`: `(a?.b) = 1` 在 IR 阶段报 SyntaxError.
- `language/statements/switch` 剩 14 个都是登记过的 `cptn-*` (完成值, 与作用域无关). `assignmenttargettype` 剩 20 个与可选链无关.
- 写用例时发现的三个问题都不在本卡修, 登记为待决: Q58 编译模式嵌套 yield / await 被提前求值 (上游), Q59 `switch` 里没走到的 case 中的函数声明没初始化 (上游), Q60 调试器取行号表抛异常 (fork).

### 给宿主卡 (P9.5 - P9.7) 的注意点

- jar 从本卡最终提交重建; Q60 若选 A 先修, jar 要等那张卡.
- 脚本行为变化, 进宿主 changelog 的行为变化:
  - `a?.b()` 在 b 不存在时 TypeError (原来得 undefined).
  - `a?.b.c` 在 `a.b` 为 undefined 时 TypeError (原来得 undefined); `undefined?.b.c` 得 undefined (原来 TypeError).
  - `missing?.()` ReferenceError, `undefined.b?.()` TypeError.
  - `a?.b[c] = 1` 与 `(a?.b) = 1` 是 SyntaxError, `` a?.b`x` `` 与 `new a?.b()` 是 SyntaxError.
  - `eval?.()` 是间接 eval.
  - 块内的 async 函数, async 生成器, 生成器声明在块外读不到.
- 宿主 `app/src/main/assets` 下的 `.js` 没有 `?.` 用法 (只读 rg 结果 0), 模块不受影响. 用户脚本里 `x?.y.z` 依赖旧行为的只有 "中途为 undefined 不报错" 这一类.
- 钩子改动不影响 `DebugFrame` 与 `Dim`; 调试器的问题是 Q60.

### 跑验收时的几点

- 重生成 17 分 26 秒, 这次 `BUILD SUCCESSFUL`: `Symbol.asyncDispose` 已按目录汇总登记, 不再报 FAILED.
- 第一次全量 29 失败, 多出的 2 项都是上游断言写的旧行为: `delete eval; eval?.()` 得 undefined (规范先 GetValue, 是 ReferenceError, 与 V8 相同), `x?.y` 的 icode 文本. 限定集里没有这两个类, 只有全量才看得到. 改断言 (c04ebdea9) 后在最终提交上重跑全量, 27 项与基线同名.
- 微基准: 钩子只在编译期多一个判断, 普通调用生成的代码不变, 但改动碰到 `transformFunctionCall`, `generateCallFunAndThis`, `generateLookupResult`, 按卡片要求交替 5 轮复测, 数字在附录 A. `x?.y` 本身比原来多一次 local 存取与清除, 基准没有覆盖这一项.
- 用例里 `log.join` 把 undefined 变成空串, 断言写 `String(x)` 再 push; `o?.[u?.a].b` 确实该 TypeError (下标是 undefined, 属性读取得 undefined 再取 `.b`).
- `yield o?.m(yield 'k')` 踩到 Q58, 用例写成 `var r = ...; yield r`.

## Q58 / Q59 / Q60 (2026-11-02, 子会话 rhino-q58)

提交: fc6801b77 (回填 Q57-Q60), 45068b14a (Q58), 1ab1b04a1 (Q59), 91aa261a5 (Q60), c5ce6d199 (10 语 changelog). 验收数字见 ROADMAP 附录 A "基线 Q58 - Q60" 与附录 C 各行的 "结果". 证据 `build/upstream-sync/class-q58-20261102/`.

### Q58 的改法

- 原来 yield 点先存操作数栈再求操作数. 存栈的数组一个生成器只有一份 (`stackState`), 操作数里的内层 yield 在栈不空时会覆盖外层存好的内容. 上游的绕法是把内层 yield 提到外层之前求值 (`findNestedYield`, 值存进名字 `__nested__yield__N`), 代价是顺序错, 短路失效.
- 现在 `generateYieldPoint` 先调 `ClassBodyCodegen.yieldValue` 求操作数 (含 `yield*` 的包装), 再存栈. 栈不空时操作数暂存一个局部变量, 存完栈读回并释放, 之后才 `generateSaveLocals`, 所以它不进生成器状态. "存栈, 返回, 恢复" 在一个 yield 点内连续完成, 不再嵌套, 一份 `stackState` 够用. `top` 是栈顶减去操作数.
- 操作数求值时 JVM 栈不再是空的, 这与 `f(1, yield 2)` 的情况相同, 类型由 `StackSpills` 负责.
- 提前求值掩盖了一个上游缺陷, 这笔一起修: `visitEnterScope` 在初值表达式之后才给 `variableObjectLocal` 加引用, 初值里的 yield 不保存新作用域, 恢复后回到外层, `[a, b] = [1, yield 2]` 报 `$0 is not defined` (修前这个写法就错, 但 `yield ([a, b] = [1, yield 2])` 因内层被提前而碰巧正确, 不修会倒退). 引用改到存进局部变量之后立刻加.
- 用例 `NestedYieldTest` 25 个, 临时换回修前的 `BodyCodegen` 跑一次, 19 个失败 (`q58-before-fix.log`), 修后 0 失败.

### Q59 的改法

- 只处理 ES6 起的 `FUNCTION_BLOCK_SCOPED`. `transformSwitch` 的每条语句经 `BindingLowering.inCase`: 块级函数进列表, `closeSwitch` 之后 `enterCases` 把它们放到 SWITCH 节点之前. 它们在 switch 的块里, 而 switch 表达式在块外的 `outer` 里先求值, 所以表达式看不到它们, case 的 selector 看得到.
- 原位置留什么: 没有 Annex B 提升的 (严格模式, 生成器, async, let 冲突) 留 EMPTY; 有提升的留 `EXPR_VOID(CLASS[BLOCK_FUNCTION])`.
- 入口不能复制到 var: 两个后端按 `isAnnexBHoisted` 决定 `CLOSURE_STMT` / `initFunction` 是否顺带复制, `inCase` 读完就 `setAnnexBHoisted(false)`, 入口只初始化块级绑定.
- `ClassRuntime.hoistBlockFunction` 读块级绑定写到函数作用域, 走法与 `OptRuntime.initFunction` 的 hoist 相同. 读的是当时的值, 所以 `case 1: f = 1; case 2: function f() {}` 的外层 `f` 是 1 (B.3.3.1).
- 三个后端: 解释 `CLASS_BLOCK_FUNCTION` (string op, 无操作数字节), 编译 `ClassBodyCodegen.generate` 的 case, V2 `ClassBlockFunction` 加 `ClassInstructionsTest` 一行 (附录 C Q11 的做法).
- ES6 之前的 `FUNCTION_EXPRESSION_STATEMENT` 不动, 走到才初始化, 有用例守着.
- 普通块没有修: `transformBlock` 把声明提到块首, Annex B 的复制也跟着提前, `{ f = 1; function f() {} }` 之后外层 `f` 是函数, 规范是 1. 不在本卡范围, 登记 Q61.

### Q60 的改法

- `bytecodeSpan` 加 8 个 case, 改包可见给门禁用. 同一个缺陷也让 `rhino.printICode` 打开时的转储对这些 icode 抛异常 (`dumpICode` 核对长度), 一并好了.
- 门禁在 `ClassChainUniquenessTest`: `operandsOfForkIcodesAreInTheirSpan` 读 `ClassInterpreter.java` / `SpreadCall.java` 的源码, 取每个 fork icode 发射语句之后紧跟的 `gen.addUint8` 个数, 与 `bytecodeSpan` 对照; `forkIcodesDumpWithTheirSpan` 编译一段含全部 fork icode 的脚本走一遍转储, 转储逐条核对长度, 脚本没覆盖新 icode 时报错. 临时去掉 `CLASS_TDZ` 的登记, 两个都失败 (`q60-mutation.log`).
- 没有用录制发射的办法: `generateNestedFunctions` 直接 `new CodeGenerator`, 子类只能看到顶层脚本, 而 `await`, `super()` 都在嵌套函数里, 要在上游文件再加接缝. 源码扫描的代价是操作数必须紧跟在 icode 之后写, 现有发射都是这样.
- `DebuggerLineNumbersTest` 覆盖探针的 15 类写法, 另有一例在调试器下真正运行 (含 class, for-of, `for await`). `DimLineNumbersTest` 在 `rhino-tools`, 那个测试模块有 module-info, 类与方法要 public, `Dim` 要先 `setGuiCallback`, 否则 `registerTopScript` 空指针.

### 给宿主卡 (P9.5 - P9.7) 的注意点

- jar 从本卡最终提交重建, Q61 若选修就要等那张卡.
- 设备上补调试模式用例: 宿主 `rhino/debug/Dim.java` 的 `onEngineCreate` 在引擎创建时 `setGeneratingDebug(true)` 并设 `Debugger`, 条件是 `Debugger.attach(execution)` 记下的执行 id 与引擎相同 (`shouldAttachDebugger`). 入口是 `DebuggerSingleton.get()`, 编辑器走 `EditorView` 的调试菜单到 `DebugToolbarFragment` 的 `mDebugger.attach(execution)`. 插桩用例照这条路径运行一个含 for-of, `class B extends A`, `for await` 的脚本即可, 修前在编译完成的 `handleCompilationDone` -> `Dim.SourceInfo` -> `getLineNumbers` 抛 `IllegalStateException`. 宿主调试模式走解释模式 (`setOptimizationLevel(-1)`).
- 行为变化, 进宿主 changelog: `switch` 里没走到的 case 中的函数在进入时就有值 (原来 undefined), 外层 var 仍要走到声明才赋值, 与之前相同; 嵌套 yield / await 的两项只影响编译模式, 宿主走解释模式, 设备上行为不变.

### 跑验收时的几点

- 全量 18 分 56 秒; 重生成 16 分 27 秒, `BUILD SUCCESSFUL`, properties 没有变化, 用 `propdiff.py` 核对过 (解锁 0, 新增失败 0, 标签变化 0). 编译模式单独登记的失败只有 `completion-values-fn-finally-abrupt.js`, 所以 Q58 没有解锁.
- 卡片提到的 `ES6GeneratorTest` 仓库里没有这个类, 生成器用例是 `tests` 模块的 `Generator*` 与 `es6/GeneratorFunctionTest`, 都在全量里.
- `assertWithAllModes_ES6` 连类型一起比较, 数字与布尔的结果要包 `String(...)`.
- 门禁脚本 `ALL_FORK_ICODES` 里几个不直观的触发条件: `CLASS_PARAM_SCOPE` 要默认值用到函数体声明的名字, `CLASS_INIT_FIELDS` 在基类构造器, `CLASS_ITER_REST` 只在参数解构, `CLASS_THIS` 在派生类构造器, `SPREAD_CALL_ON_SUPER` 是 `super.m(...x)`.
- 微基准没有跑, 理由在附录 A "基线 Q58 - Q60".

## Q61 (2026-11-02, 子会话 rhino-q61)

提交: a77ef319e (回填 Q61), 23dce8a34 (Q61, Q63), c50ae36cb (Q62), 71e4e3cd9 (10 语 changelog), cc30a3068 (Q63 限宽松模式), 1db4c7ab1 (properties). 验收数字见 ROADMAP 附录 A "基线 Q61 - Q63" 与附录 C 各行的 "结果". 证据 `build/upstream-sync/class-q61-20261102/`.

### Q61 的改法

- `IRFactory.transformBlock` 仍由上游把声明收进 `functions` 提到块首, 块级绑定因此还在入口初始化. 钩子只在原位留下 `BindingLowering.evaluation`: 有 Annex B 提升的留 `EXPR_VOID(CLASS[BLOCK_FUNCTION])` 并 `setAnnexBHoisted(false)` (入口不再顺带复制), 其余留 EMPTY. ES6 之前的 `FUNCTION_EXPRESSION_STATEMENT` 走同一分支, 留 EMPTY, 行为不变 (入口赋给外层 var).
- Q59 的 `inCase` 改名 `inBlock`, 块与 switch 共用, 只负责 "语句是不是块级函数声明", 新增标签函数: `transformLabeledStatement` 的结果是 `BLOCK[label, statement, target]`, 取第二个子节点进 `functions`, 原位换成 `evaluation`. 块的循环里普通语句走 `inBlock` (改动的上游行), 普通函数声明在上游的分支里, 所以钩子分两处.
- 三个后端没有新代码: 解释 `CLASS_BLOCK_FUNCTION`, 编译 `ClassBodyCodegen` 的 case, V2 `ClassBlockFunction` 都是 Q59 的. 块级绑定的读取依赖块是真实的作用域对象: 含函数的函数都 `setRequiresActivation`, `createScopeObjects` 为真.
- 块里 `evaluation` 的节点不带行号, Q59 那里传的 `node.getLineno()` 其实总是 -1 (`Node.newString(Token.FUNCTION, ...)`), 一并去掉.

### Q62 (顺带修, 已先行) 解构 catch 参数

- `*-skip-early-err-try.js` 一批早就登记在 properties, 不在 Q61 的描述里. `catch ({ f })` 的 f 到 `transformTry` 才成为 catch 体的 `let`, 解析期的 `hasAnnexBConflict` 看不到, 块内同名函数因此提升. 不能在解析期 `defineSymbol`: IR 阶段的 `let` 会报重复声明.
- `BindingLowering.catchParameter` 用现成的 `boundNames` 记下名字 (按 catch 的 Scope), `Parser.function` 登记候选之前经 `boundByCatchPattern` 沿作用域链查到函数边界为止. `catch (f)` 不受影响 (B.3.5).

### Q63 (顺带修, 已先行) 顶层的标签函数

- 顶层的标签函数算顶层函数声明. `nameOrLabel` 判断 `labelsTopLevelFunction` (下一个 token 是 function, 当前作用域就是脚本或函数, 非严格, ES6 起) 后按 `FUNCTION_STATEMENT` 解析, 不走 `statementHelper`: 后者的 `case Token.FUNCTION` 分不清 `l: function f() {}` 与 `l: if (x) function f() {}`, 用例 `anIfStatementIsNotALabelledFunction` 守着.
- 严格模式不走这条路: 第一版没有判断, 重生成时 `if/labelled-fn-stmt-{first,lone,second}.js` 的标签从 `non-strict` 变成全模式 (`propdiff` 的 label-changed, 严格模式下原来经块级函数的路径报错, 钩子绕过了它), 改为只对宽松模式生效, 用例 `strictCodeStillRejectsALabelledFunctionAsASingleStatement` 守着.
- 规范禁止的写法在宽松模式仍然接受 (`if/labelled-fn-stmt-*` 的 `non-strict` 继续登记): `l: function* g() {}`, `if (c) l: function f() {}`. 最后一个在顶层改为无条件提升, 是这一项唯一的副作用. 不改成拒绝, 理由同 Q54 (旧脚本一个不坏).

### 给宿主卡 (P9.5 - P9.7) 的注意点

- jar 从本卡最终提交重建, 不用再等其他 fork 卡.
- 行为变化, 进宿主 changelog: 块内函数声明之前, 从块外 (块外定义的闭包, 或提前跳出块之后) 读外层 var 得到 undefined, 原来是函数; 块内自己调用不受影响, 块级绑定仍在入口初始化. 另外两项 (解构 catch 同名函数不再提升, 标签函数提前初始化) 写法极少, 不必单列. 只读核对过宿主 `app/src/main/assets` 的 11 个 `.js`: 标签形式的 2 行是对象字面量成员, 没有标签函数.
- 两个新钩子都只在编译期, 运行时没有新的 icode, 宿主 slim jar 不用改.

### 跑验收时的几点

- 重生成跑了两遍: 第一遍 15 分 36 秒, `propdiff` 的 newly failing 是 0, 但 label changed 3 (严格版本的失败), 只看新增失败会漏掉; 修正后第二遍 16 分 9 秒, 三项都干净. 第一遍的对照留在证据的 `first-regen/`.
- 全量 20 分 32 秒. `junit_failures.py` 的单目录输出带 ` :: 错误信息`, 与基线的 names 比较之前要切掉.
- 块的 Annex B 用例在 `annexB/language/{function-code,global-code,eval-code}/block-decl-*`, 没有 `annexB/language/statements/block` 这个目录. `*-update.js` 这类用例在块结束之后才读外层 var, 所以 Q61 的时机问题 test262 看不出来, 回归靠 `BlockFunctionsTest`.
- 用例里 `assertWithAllModes_ES6` 连类型一起比较, eval 的完成值要包 `String(...)`.
- 微基准没有跑, 理由在附录 A "基线 Q61 - Q63".

## P9 宿主 (2026-11-03, 子会话 rhino-p9b)

roadmap 最后一张卡, P9.5 / P9.6 / P9.7 与附录 C Q62 / Q63 回填. 证据目录 `build/upstream-sync/class-p9b-20261103/` (git 忽略).

提交: fork caa3e3b54 (Q62 / Q63 回填), 3e0f62702 (Q64 / Q65), 356418b38 (changelog), 61602b7fe (Q66), 6ad0d396b (Q67), 本节所在提交; 宿主 a1f24cc27 (jar), 9a5c68c6d (P9.5), bbeec3643 (P9.6), 008c59bea (收尾复查的两处修复), 7aa27d5b2 (T1 场景的数据竞争); 文档站 b840ba4 + fa8b5a2, 离线文档 0dfefaa, TypeScript Engine 52cc6b7, Ace Editor 05faeb0. 全部只本地.

### jar

- JDK 25 shadowJar, 基于 6ad0d396b, sha256 `9308d108238951bbe19f7ff218ae6364e0b674e5c7047a92d6c95986810f3ed6`, 3529162 字节. 对宿主原 jar (`a5049a70`, 3394845 字节): 条目 1477 -> 1550, 新增 73 个类, 删除 0, 改动 394 (`jar-diff.txt`). slim 排除项 331 不变, 没有新增优化器类 (`slim-check.txt`).
- 表面基线 `surface-jvm.txt` -1 +17, 随 jar 同一提交. 另有两个夹具跟 jar 走: `jvm-npm.js` (行号), `JsoxModulesTest.txt` (`5e-324` 的打印).
- 全程只换一次. 卡片的顺序是先换 jar 再做 P9.5, 但 Q64 - Q67 都是做 P9.5 时才发现的, 所以 jar 留在隔离克隆, P9.5 与 P9.6 通过后才和产品代码一起搬进共享工作区.

### Promise 统一的设计

宿主线程有四种: 脚本主线程 (mainTimer), `threads` 线程 (各有 Timer 与常驻 Context), UI 线程 (mUiTimer, Context 临时进入, ui 脚本共用一个 Context), 外来线程 (binder, OkHttp, 线程池, 没有 timer). fork 的 NativePromise 按单线程写, 宿主补的是 "谁来运行反应":

- 检查点: `EventLoopContextFactory.doTopCall` 在顶层调用结束时排空, ContinuationPending 也算结束 (协程挂起之后栈是空的). `Loopers.queueIdle` 空转前再排一次, 接住顶层调用之外入队的任务. `AutoJsContext.inCheckpoint` 防重入: 队列里的任务调用脚本函数本身也是顶层调用, 不防的话 `helper()` 结束时会在函数中途运行别的反应 (`aTopCallInsideATaskRunsNoMicrotasks`).
- 转交: `AutoJsContext.forwardTask`. `home == null` 是落定: 当前线程没有 timer 时转主线程, 在顶层调用里就地入队, 否则投到本线程 timer. `home != null` 是 await: 回到函数所在线程; 那个线程已结束或没有 timer 时返回 false, 在落定线程继续. `RuntimeEventLoop.post` 经 `RhinoUtils.withRhinoContext` 进入 Context 后在检查点里运行, 投递被拒绝 (timer 已停) 时丢弃.
- `wait()`: `SettlementLatch` 每轮先 `runMicrotasks()`, 这是嵌套运行, 不报告未处理 rejection: 外层这一轮之后还可能处理它 (`waitRunsReactionsAndLeavesTheReportToTheEndOfTheTurn`). 已落定就返回, 所以 W2 不再顺带运行到期的 timer.
- 协程: `captureContinuation` 的 IllegalStateException 转成 `error_continuation_cannot_suspend_here` 的 TypeError. `Continuation` 记下失败, 之后的 `resume` 不恢复. async 函数的帧 `parentFrame = null`, 所以捕获必然失败; 反方向 `continuation.await(asyncFn())` 只是等一个 Promise, 不受影响.
- 分发器: `ScriptAsyncDispatcher` 每次投递后要运行微任务, 用 `AutoJsContext.runMicrotasks()`, 不能直接 `processMicrotasks()`: 协程在反应里恢复后再次挂起时 ContinuationPending 会从投递动作抛出, 被 `drain` 当成首个失败记下, 排在它之后的真实错误就丢了 (`Timer.runCallback` 只吞 ContinuationPending). 全部宿主代码里 `processMicrotasks` 现在只在 `runMicrotasks` 里调用.
- Q6: `AutoJsContext` 打开 `setTrackUnhandledPromiseRejections(true)`, `microtaskCheckpoint` 排空后 `process`, `ScriptEventLoop.describeRejection` 写 Context.toString + stack, 打印失败时退回类名. `ScriptEventLoop` 经 `TopLevelScope` 取到, 所以 `AutoJsContext` 不认识 `ScriptRuntime`.
- Q7: `Loopers.endedByItself() = !interrupted && !scriptRuntime.isExiting`, 主 Looper 退出前 `warnAboutPendingAwaits`, 子线程退出时 `keepPendingAwaits` 把 tracker 留给主线程, 合计提示一次.

promise.js / `PromiseConstructor` 定制点的去向:

| 定制点 | 现在 |
|---|---|
| `Promise._immediateFn` (宏任务调度) | 规范微任务 (Q5), 属性不再存在 |
| `Promise._unhandledRejectionFn` | `UnhandledRejectionTracker` + `reportUnhandledRejection` (Q6), 属性不再存在 |
| `await()` | `PromiseSuspension.install` 定义在 `Promise.prototype`, 经 continuation, 不可枚举 |
| `wait()` | 同上, `SettlementLatch` 加 `microtasks` 参数 |
| `ScriptPromise` 实例类 | NativePromise, 宿主方法返回类型改 `Scriptable` |
| `TimerReactionPoster` | `ScriptEventLoop` + `forwardTask` |
| `PromiseCalls` / `PromiseJob` / `PromiseConstructor` | 删除 |
| `ResultAdapter.promise` | 不变, 构造的就是全局 Promise |
| `js_Promise` | `TopLevel.getBuiltinCtor(..., Builtins.Promise)` |
| `handleAsyncOperation` | 持 wait token 到落定之后的下一条 UI 消息 (Q7 的 "宿主异步任务") |

### Q64 - Q67

都是做 P9.5 时发现的 fork 问题, 已先行, 待维护者确认, 详见附录 C. Q66 与 Q67 由差分与新用例发现: `PromiseDifferentialTest` 的错误文字带 `(main.js#4)` 且丢 stack, 报告顺序随 identity hash 变化 (Q66); `aSuspensionInAnAsyncFunctionIsCaughtInIt` 里捕获失败后 `log('no')` 被运行 (Q67, 帧已冻结, 恢复时用的是原帧).

### 设备

- 结果表在附录 B. `async-cases.js` 13 例, Kotlin 另 13 例 (协程, 控制台, 结束判定, ui 模式, 调试器). 用例里 `verdict` 用 `await` 取结果而不是 `then`: then 的反应运行在落定线程, 跨线程用例结束时 `clearInterval` 会落在错的线程上, 用例挂住.
- 调试用例要让 `attach` 先于引擎创建: 编辑器流程里两者有竞争, 用例的 `HeldFileSource` 把引擎线程卡在 `engineName` 上, 到 `attach` 之后才放行 (`execute` 在调用线程上也读 `engineName`, 按线程区分).
- `device_promise_check.py` 改成对照 `SCENARIOS` 期望表, 只打印失败项与通过数. 临时 AVD 要先授存储权限, 否则 0 行输出像超时.
- `device_promise_check.py` 在 XQ-AT72 上出现过一次 17 / 18: `T1-callback-thread` 缺 `java:main`. 这是场景脚本的数据竞争, 不是产品问题: 两个反应同时在两个线程上 `push` 同一个数组. 探针 `t1-probe.js` 400 轮里数组 7 轮少元素, 各自的计数器 0 轮丢失, java 反应全部在主线程 (`t1-probe-result.txt`). 宿主 7aa27d5b2 改成各用一个变量, 之后 XQ-AT72 连续 3 遍 18 / 18.
- 手写的 project.json 要有 packageName / versionName / versionCode, 否则 `useFeatures` 不生效, `continuation.await` 报的就是 "协程无法在此处挂起".
- bench (us, `device_promise_check.py --bench`): XQ-AT72 resolve+then 182.76, new+then3 334.34, reject+catch 228.27, then-throws+catch 355.47, all10 1487.15, wait-resolved 273.92, await-resolved 539.41, queued+wait 97.21, queued1200+wait 106.35. API 35 AVD 61.73 / 113.56 / 57.15 / 95.35 / 606.25 / 141.35 / 129.13 / 25.02 / 28.37. API 24 AVD 17.63 / 37.15 / 32.54 / 53.74 / 220.38 / 37.79 / 108.84 / 14.42 / 18.33. 宿主 ROADMAP 记录的 Kotlin 实现 (XQ-AT72, bg): resolve+then 121.0, new+then3 332.8, reject+catch 287.1, then-throws+catch 359.1, all10 1139, wait-resolved 190.8, await-resolved 543.1. 调度组与构建都不同 (这次 fg), 只作量级参考, 同一量级.

收尾复查的新用例 `aCoroutineAwaitsOneAfterTheOtherThroughADispatcher` 在未修复时失败, 但失败原因不是上面的分发器, 而是更早就有的缺陷: `AutoJsContext.resumeContinuation` / `resumeContinuationWithError` 声明返回非空 `Any`, 恢复后的代码以 JS null 结束时 (这里是最后一条语句 `runtime.putProperty`) 抛 `NullPointerException: resumeContinuation(...) must not be null`. 协程主脚本的完成值就是这个返回值, 回调的返回值同理, 所以 2023 年起一直有. 同样以 `runtime.putProperty` 结尾的 `rhino-async-coroutine` 用例没有失败, 按代码看是因为它最后一次恢复发生在 async 函数里, NPE 变成了那个函数的 rejection (推断, 没有单独验证). 改成 `Any?`, JVM 用例 `ContinuationResumeTest` 的 `aResumedScriptMayEndWithNull` / `aRejectedScriptMayEndWithNull` 修复前失败, 修复后通过. 分发器那处的修复没有单独的失败用例: 现象要 ContinuationPending 之后紧跟一个真实错误, 在设备用例里构造不出确定的顺序, 这里按代码推理修复.

### 文档

`api/asyncAwait.md` 的说法: 语法示例在 Rhino shell 上跑过, 其余在 API 35 模拟器的项目脚本上核对 (`doc_check`, 未入库): 静态方法齐全, `wait()` 不要协程, 顶层 `await 1` 是 SyntaxError, `continuation.await(asyncFn())` 取得 200, `continuation.delay` 在 async 内是 TypeError, http 的 then 在 UI 线程, 线程结束后 await 在落定线程继续, warn 的位置是完整路径. 文档站 `generate_markdown` 只写 zh-Hans 时跳过跨语言校验 (见记忆), `--check` 失败是预期. 文档站 BAT 用不带 `--verify-offline` 的方式, 与 P7.4 相同.

### 清理

最终汇报与看板写明. 证据目录保留门禁, 设备与 jar 对比的输出 (含两个 jar), 没有 hprof 与完整 logcat.

## Q64 优化 (2026-11-03, 子会话 rhino-q64)

把 Q64 多出的开销压回附录 C Q8 = B 的 10% 硬门槛以内, 语义不变, 之后第二次换 jar. 证据目录 `build/upstream-sync/class-q64-20261103/` (git 忽略).

### 进度

- 第 1 笔 ea29f5c64: 附录 C Q64 - Q67 回填.
- 104a623db: 基准加 `awaitPending` (`await` 一个 async 函数的返回值, 反应在落定之前挂上). `awaitSettled` 等的是已落定的 promise, 而多数真实的 await 不是, 只测它会漏掉加锁最多的路径.
- 34f5b3d5d: 优化 (下面 "入库的改法"), 竞争用例, HOOKS 合计 1074. 全量 JDK 21 五模块 175109 例 27 失败 21 跳过, 27 项与 rhino-p9b 逐条同名 (`full-failures.txt`, `now.names` 对 `base.names`), 全部模块 `spotlessCheck` 通过. 微基准过 10% 硬门槛, 数字见附录 A "基线 Q64 优化" 与下面 "微基准".
- jar (第二次): JDK 25 shadowJar, 基于 e492f5889 (运行时代码同 34f5b3d5d), sha256 `4295ee0e5ca2111bb5c524c347904b87a30150b945dd17aaedecba1e625072b3`, 3529198 字节. 对 9308d108 条目 1550 -> 1550, 新增 0, 删除 0, 改动 8, 全是 `NativePromise` 及其内部类与 `AsyncThreads` (内部类只是源码行号挪了) (`jar-diff.txt`); slim 排除项 331 -> 331, 没有新增排除 (`slim-check.txt`). 隔离克隆 E:/.cache/aj6-q64 (宿主 7aa27d5b2) 先验: 单测 6075 例 0 失败 27 跳过, 表面基线与夹具不变, assemble 三项成功. 换入共享工作区: 宿主 c622d1ad2 (只有 jar, 在另一个会话的 3a3559cce / ee4e390b5 之后).
- 设备复跑 (共享工作区 c622d1ad2 的构建): 两台临时 AVD 与 XQ-AT72 的结果与 P9.6 相同, XQ-AT72 的 inrt `viewSubclassInUiMode` 照旧因锁屏不绘制, 在 22120RN86C 上补跑 27 / 27, 表在附录 B. 共享工作区复验单测 6076 例 0 失败 27 跳过, assemble 三项通过.
- 宿主克隆的 Kotlin 用 in-process (`-Pkotlin.compiler.execution.strategy=in-process`, Gradle 堆 14g): 当时另一个会话的 Kotlin 守护进程在跑, 不与它共用 (记忆: 共用会 GC 抖动), 结束后也没有要清理的 Kotlin 守护进程. 单测 8 分 21 秒, assemble 三项 6 分 26 秒.
- 判断: `awaitSettled` 路径上 Q64 新增的只有 `react` 里的 `synchronized addIfPending` 与两个 `atHome` lambda; 分配不变说明 lambda 被 C2 消掉了, 一进一出两次 CAS 正好约 10 ns. 这条路径上 promise 已落定, 用不到锁.

### 入库的改法

一处就够, 没有试第二种: `state` 改 volatile, 已落定的 promise 不进锁. `addIfPending` 先查再锁, 锁内重查; `react` 先看 PENDING, 已落定时连 `atHome` 也不包; `atHome` 里的 `Runnable` 只在跨 Context 时才分配 (C2 本来就消掉了, 这条对 Android 上的 ART 有用). `then` 不用改, 走 `addIfPending` 的快路径.

为什么语义不变: `result` 写在 `state` 之前, 而 `state` 是 volatile, 读到非 PENDING 就一定读得到 `result`, 所以快路径可以不进锁. 落定之后状态不再变, 看到 PENDING 的线程走原来的锁内重查, 与原来相同. 线程去向 (`atHome` 与 `hop`) 没有动.

`fulfillPromise` / `rejectPromise` 与挂反应的路径仍然加锁: 待定的 promise 要靠它不丢反应, 这正是 Q64 要的语义.

### 竞争探针

`AsyncThreadsTest` 的 `aReactionAddedWhileAnotherThreadSettlesIsNotLost` 改成也核对反应拿到的值, 新增 `anAwaitWhileAnotherThreadSettlesIsNotLost` 走 `react` 这条路. 探针脚本改克隆里的文件, 改完校验确实写进去了.

- 20 万轮 (两个用例各一遍, 默认是 2 万轮) 7 例全过, 154.8 s, `q64-race-200000.log`.
- 负控: 克隆里去掉 `addIfPending` 的 `synchronized`, 默认 2 万轮两个用例都失败, then 19911 / 20000, await 19913 / 20000 (`q64-without-lock.log`), 所以这两个用例确实抓得到丢反应.

坑: PowerShell 工具里的 `Set-Content` 没有 `-NoNewline`, 第一遍探针的改动都没写进去, 7 例 18 s 全过的结果作废. 判断依据是耗时, 改完要校验.

### 微基准

三个 jmh jar 都在 `104a623db` 的基准上构建 (`jmh-base.jar` 是 caa3e3b54 加该提交的基准, `jmh-head.jar` 是 104a623db, `jmh-optA.jar` 是它加本节的改法, 运行时代码与 34f5b3d5d 相同), sha256 在 `jmh-jars.sha256`. JDK 21, `jmh_alternate.py` 交替 5 轮, us/op (每次调用 1000 次操作), 原始输出在 `jmh/`:

| 项 | caa3e3b54 | Q64 之后 (head) | 优化后 | 负载中位数 |
|---|---|---|---|---|
| `awaitSettled` 编译 | 87.07 | 100.49 (+15.4%) | 87.98 (+1.0%, 比值 +0.3%) | 12.5 |
| `awaitSettled` 解释 | 202.42 | 212.92 (+5.2%) | 203.15 (+0.4%, 比值 +0.6%) | 15.5 |
| `awaitPending` 编译 | 1721.69 | 1767.53 (+2.7%) | 1750.50 (+1.7%) | 17 |
| `awaitPending` 解释 | 2323.56 | 2382.08 (+2.5%) | 2374.80 (+2.2%) | 22.5 |
| `thenSettled` 编译 | 993.55 ± 102.7 | 1009.65 (+1.6%) | 1010.97 (+1.8%, 误差 ± 23.8) | 22.5 |
| `thenSettled` 解释 (第二遍) | 1178.94 ± 136.5 | 1176.33 (-0.2%) | 1201.11 (+1.9%, 误差 ± 32.2) | 21.5 |

- 每次 await: Q64 之前到之后多 13.4 ns (编译) / 10.5 ns (解释), 优化收回 12.5 / 9.8 ns, 剩 0.9 / 0.7 ns, 在误差内.
- 分配: `awaitSettled` 127.4 / 320.4 B, `thenSettled` 3020.6 / 3308.9 B, 三个 jar 相同. `awaitPending` 编译 1431.4 -> 1527.4 -> 1479.4 B, 解释 2560.4 -> 2656.4 -> 2608.4 B: 剩下的 48 B 是待定 promise 上的两个 `atHome` 包装, 这是 Q65 "回到所在线程" 本身的代价, 优化收回了另一半 (`atHome` 里预先分配的 `Runnable`).
- class 方法调用对照 (`jmh-optA.jar`, class 对 function + prototype): 编译 27.06 对 27.17 (-0.4%), 解释 286.33 对 290.12 (-1.3%).
- `thenSettled` 解释模式第一遍的负载中位数 32.5 (另一个会话的 Gradle 9.7.1 守护进程在跑), 超过 25, 不采用, 只留 `jmh/then-Interpreter-1/`; 第二遍有效.
- `thenSettled` 两遍解释都比 head 高 2% 左右, 在误差内. 可能的来源是落定时 `state` 的 volatile 写. `AtomicReferenceFieldUpdater.lazySet` 可以省掉 StoreLoad 屏障, 但它按字段名反射, 宿主的 R8 与 slim jar 有风险, 收益在误差内, 不试.

### 没有改的

- `onFulfill` / `onReject` / `onResolution` (上游给 Java 嵌入者的公开方法) 挂反应时仍不加锁. fork 与宿主都不调用它们 (只有上游 `NativePromiseTest`), 多线程嵌入者要用时应改走 `addIfPending`.
- 宿主 `AutoJsContext.forwardTask` 每次 resolve 都查 `ScriptEventLoop.of(owner)`, 微基准量不到 (默认 `forwardTask` 被 C2 内联成 false), 要量只能在设备上 (`device_promise_check.py --bench`).

### 给宿主的注意点

- 行为不变, 宿主 changelog, 文档站与插件 README 都不用改; 共享笔记 `aj6-p9-changelog.md` 第 3 行补了宿主提交 c622d1ad2.
- `AutoJsContext.forwardTask` 的签名没变. 已落定的 promise 上 `then` / `await` 不再经过 `atHome`, 反应直接排进当前 Context, 与 Q64 之前的单线程路径相同; 待定的 promise 仍按 Q65 回到 async 函数所在线程.

### 证据与清理

证据目录只留文本: 微基准原始输出 (`jmh/`) 与 jmh jar 的 sha256 (`jmh-jars.sha256`), 全量日志与失败清单, 门禁输出, 竞争探针, jar 的 sha256 / 条目差异 / slim 核对, 宿主克隆与共享工作区的构建日志, 设备日志, `AGENTS.md` 副本与 sha256. jar 都能由提交重建, 不保留. 清理结果写在最终汇报与看板.


## Q68 async 取栈 (2026-11-13, 子会话 paper-rhino-fix)

来源: 3-Paper 主题 Q90 = A (宿主回归 `tools/paper-pdf/device_regression.py` 的 `sync.beforeAwait` 在全部设备上失败, 交接见 3-Paper 共享笔记 `paper-integ-handoff.md` 缺陷 1). 解释模式下, async 函数第一个 `await` 之前的嵌套调用里取 `new Error().stack` 抛 `ArrayIndexOutOfBoundsException` (`InterpreterData.getLineNumberFromPc` <- `AInterpreter.getScriptStackElements` <- `RhinoException.getScriptStack`), 编译模式正常. 证据目录 `build/upstream-sync/paper-rhino-fix-20261113/` (git 忽略).

### 根因

三处, 前两处是上游缺陷, 第三处是 P9 的 async 实现.

1. `CodeGenerator.updateLineNumber` 把行号写进 `InterpreterData.firstLinePC` (上游自 2008 年起; 字段注释是 "PC for the first LINE icode"). `CallFrame` 构造时用它初始化 `pcSourceLineStart`, 帧在执行第一条 LINE 之前取栈就把行号当 pc 读 icode: 行号 >= icode 长度时越界, 否则读出别的字节当行号 (小脚本里得到 `s.js:1505`). 普通函数一进来就执行 LINE, 看不出来; async 函数体在外层帧的 GENERATOR 指令里同步运行, 外层帧还没执行过 LINE, 所以首段必现. 生成器的外层帧只创建生成器对象, 不运行函数体, 所以 async 生成器首段本来就对.
2. `ACallFrame` 的复制构造 `parentPC = parentFrame.parentPC`, 取的是父帧的 parentPC (祖父帧里的 pc), 应是被复制帧自己的 `parentPC`. 续体恢复 (`cloneFrozen`) 之后, 嵌套调用里取栈同样越界或行号错 (探针: 长脚本 Index 1551 / length 19, 短脚本 `a` 帧第 7 行应为第 8 行). 宿主的 `continuation.await` 走这条路径.
3. 解释模式 async 首段的栈比编译模式多一层: `resumeGenerator` 把函数体帧接在 `cx.lastInterpreterFrame` 后面, 而这时它是外层帧 (正在执行 GENERATOR 的那个), 于是外层帧 (同名, 行号是函数的第一行) 出现两次, 调用者在它后面. 编译模式与 V8 都是函数体帧直接接调用者.

### 改法

- `CodeGenerator`: `firstLinePC = iCodeTop + 1`, 即第一条 LINE 的操作数位置, 与 `DoLineChange` 里 `pcSourceLineStart = frame.pc` (指向操作数) 一致. 钩子 1 行.
- `ACallFrame` 复制构造: `parentPC = original.parentPC`. 钩子 1 行.
- `Interpreter.generatorCreate` 的 async 分支: 启动函数体前把 `cx.lastInterpreterFrame` 临时换成外层帧的调用者 (`parentFrame`, 没有时是 `previousInterpreterFrame`), finally 还原. 这样函数体帧直接接到调用者, 与编译模式一致. `previousInterpreterFrame` 只用于取栈与退出时恢复 `lastInterpreterFrame`, 换的时间只在 `AsyncRuntime.start` 期间. 钩子 7 行.
- 合计 9 行, HOOKS 1074 -> 1083 (async 338 -> 347).

已知的小差别 (不改): async 函数由 Java 调起 (例如 `forEach` 的回调) 时, 取栈的分组比 `interpretLoop` 的 Java 帧少一组; `getScriptStack` 的输出顺序仍然正确, 只有 `getPatchedStack` (Java 栈里插 JS 行) 把这几行放早一个 Java 帧.

### 回归测试

`rhino/src/test/java/org/mozilla/javascript/tests/classsyntax/AsyncStackTest.java` 10 例. 每例在 `leaf` 里取一次 `new Error('x').stack`, 经 `middle` 嵌套调用, 把每帧写成 `name:line` 比对; 解释 / 编译两模式同一断言 (`AsyncScripts.assertLog`), 期望值就是编译模式的栈.

- async 函数 await 前后, 函数位于 120 行之后 (修前越界), 箭头函数, class 方法, 对象字面量方法, async 生成器 (await 前, await 后, yield 后由 `then` 回调恢复), 嵌套 async 调用, 引擎错误 (ReferenceError 的 `lineNumber` 与 `stack`).
- 续体两例 (只有解释模式): 捕获后恢复, 在恢复后的嵌套调用里取栈, 短脚本与 120 行之后各一例 (修前越界).
- 修前 9 例失败 (async 生成器那例首段本来就对); 修后 10 例通过.
- `new Error().lineNumber` 两种模式都是 0 (上游行为), 所以引擎错误那例用 ReferenceError.
- 解释模式 `return f()` 是尾调用, 中间帧不进栈 (上游既有行为), 用例写成 `var s = f(); return s;`.

### 附带观察 (不改)

rhino-tools shell (`tools.shell.Main -opt -1`) 里, 跨 Java 调用嵌套 (例如 `map` 回调里再调函数) 时第三个解释器栈组起丢失, 与 class / async 无关; 普通嵌入 (宿主的用法) 正常. 登记为附录 C Q69 (A 不修, 已按推荐先行待确认). 后由 Q69 定位并修复: 触发条件是解释模式不生成调试信息时由 Java 调起的第一帧做尾调用, 不是 shell 或嵌入方式, 见 "Q69 尾调用取栈".

### 进度

- 0214ec2cf: 修复, `AsyncStackTest`, HOOKS 合计 1083, fork changelog 2026-11-13 一条 (10 语言). 定向测试集 (JDK 21): `:rhino` 731 例 0 失败 (`classsyntax` 包, 门禁四类, `ArraySpreadTest`, `ClassInstructionsTest`, 栈与续体相关 10 类), `:rhino-tools` `DimLineNumbersTest` 1 例, `:tests` 47 例 0 失败 (class / async 的 test262 四类, `StackTraceTest`, `GeneratorStackTraceTest`, `ContinuationComparisonTest`, `InterpreterFunctionPeelingTest` 等), 命令在 `targeted-cmd.txt`.
- 全量 (JDK 21 五模块 `--rerun-tasks`, 26 分 28 秒; 全部模块 `spotlessCheck` 通过): 175120 例 27 失败 21 跳过; 对基线 Q64 优化 175109 / 27 / 21 按名字对照, 27 项逐条同名, 新增失败 0; 多出的 11 例是 `AsyncStackTest` 10 例与 66c8c4193 (feedback-680 P22) 的 `AutoJsCompatibilityTest` 1 例 (`full-failures.txt`, `now.names` 对 `base.sorted`). 跑的时候本机负载 100% (宿主克隆同时在构建, 另有其他会话的模拟器), 没有超时类失败.
- jar: JDK 25 shadowJar @ 0214ec2cf, sha256 `30cc816095e700db5eac3f9d54f4ae9f06fec6af5aaa504c11f4683f22100fd9`, 3527561 字节. 对宿主原 jar `42ed3645` (66c8c4193 构建) 条目 1549 -> 1549, 新增 0, 删除 0, 改动 151, 全是 `Interpreter` 与它的 `Do*` 指令类, `ACallFrame`, `CodeGenerator` (`jar-diff.txt`); slim 排除项 331 -> 331 (`slim-check.txt`).
- JVM 复现 (`jvm-repro.txt`): 旧 jar `-opt -1` 越界 (Index 123 / length 72), 新 jar `-opt -1` 与 `-opt 9` 都正常.
- 宿主 6e4950fa3c: 只换 jar, 加 6.8.1 changelog 修复条目 (10 语言) 与审过的翻译基线. 宿主隔离克隆 (bac55ac + 本 jar, VERSION_BUILD 6641): `:app:testAppDebugUnitTest` 7314 例 2 失败 27 跳过 (`ScriptModuleArityTest` 的 camera.* 与依赖它的 `PickResultTypeInitOrderTest`, 与 feedback-680 P21 的基线相同), `assembleAppDebug` / `assembleInrtDebug` 通过.
- 3-Paper 回归: AVD_API_33 只读实例, 宿主克隆的 debug 包加 3-Paper 插件导出副本 (9787041, versionCode 24) 的 debug 包, `tools/paper-pdf/device_regression.py --ocr-sample`: 带 Rapid OCR 与不带各一遍, 都是 41 PASS / 0 FAIL / 2 SKIP, `sync.beforeAwait` 由 FAIL 变 PASS, 其余与 paper-integ 的 40 / 1 / 2 相同 (`avd-reg-ocr.log` / `avd-reg-noocr.log`).
- 设备用例 (fork AGENTS.md 第五节, 宿主克隆的 `tools/rhino/device_rhino_check.py --install` 与 `--inrt`): 预置 AVD `AVD_API_24` (x86, legacy dx) 与 `AVD_API_33` (x86_64) 只读实例并行, 两台都是 `RhinoAsyncDeviceTest` 27 / 27, `RhinoClassSyntaxDeviceTest` 15 / 15, inrt 27 / 27; 默认 Rhino 集 API 24 73 通过, API 33 71 通过 2 跳过 (跳过项同 P9.6). 结果写在 ROADMAP 附录 B "第三次 jar 复跑" (`device-*.log`).

### 微基准

修复只动解释器: async 函数每次启动多两次字段写入与一个 try / finally (`generatorCreate`), 每次 await 不变; 取栈起点与续体帧复制只在取栈与恢复时用到. 编译模式没有改动, 所以只测解释模式. jar 都带 104a623db 的基准: `jmh-base.jar` 是 66c8c4193 (修前), `jmh-fix.jar` 是它加本修复 (`jmh-jars.sha256`).

- `jmh_alternate.py` (AGENTS.md 7.2 第 8 项的做法) 两遍都因负载作废, 不采用: 第一遍负载全程 100 (`jmh/invalid-load100/`, `awaitSettled` 解释 913.16 对 1031.77, 误差 345 / 365), 第二遍负载中位数 55, 最大 100 (`jmh/invalid-load55/`, 428.17 对 273.23, 误差 103 / 42). 两个方向的差别都远大于修复可能带来的变化, 是负载造成的. 两遍的分配都是 320.4 B/op, 修前修后相同. 当天下午本机一直有其他会话的模拟器与构建 (一个 qemu 占整机约 70%), 负载降不到 25 以下.
- 改用进程内交替计时 (`jmh/alt/AltBench.java`, JDK 21): 每个 jar 一个类加载器, 各自的 Context 与作用域, 解释模式, 语言版本 200, 调用方式同 `ClassBenchmark` (调用函数后 `processMicrotasks`). 每方暖机 20 秒, 之后每轮各跑 1 秒, 顺序逐轮颠倒, 共 31 轮, 看每轮比值的中位数. 负载在同一轮里同时落在各方身上, 比值比分开的 JMH fork 稳. 第三方是同一个 jar 的第二份 (A/A 对照), 它与第一方的比值就是这台机器上的噪声. 先后两遍分别以修前和修后打头 (`<基准>-baseFirst.txt` / `<基准>-fixFirst.txt`), "低负载轮" 是三方都不超过各自最小值 1.3 倍的轮 (`jmh/alt/altstat.py`).

| 基准 (us/op, 每次调用 1000 次 await) | 打头 | 轮数 | 修前 | 修后 | 修后对修前 | A/A 对照 |
|---|---|---:|---:|---:|---:|---:|
| `awaitSettled` | 修前 | 31 | 283.29 | 284.60 | +0.33% | +1.67% |
| `awaitSettled` (低负载轮) | 修前 | 24 | 276.44 | 282.36 | +0.86% | +1.99% |
| `awaitSettled` (第 1 - 29 轮负载很重) | 修后 | 31 | 668.59 | 644.11 | -1.46% | +7.65% |
| `awaitPending` (多数轮负载很重) | 修前 | 31 | 5561.74 | 4790.19 | -4.06% | -3.55% |
| `awaitPending` (低负载轮) | 修前 | 7 | 2702.85 | 2648.70 | +1.56% | +1.97% |
| `awaitPending` | 修后 | 31 | 2705.72 | 2453.82 | -8.95% | +7.36% |
| `awaitPending` (低负载轮) | 修后 | 23 | 2661.03 | 2433.23 | -8.95% | +6.41% |

A/A 对照说明打头的一方往往更快 (位置效应, 修后打头那两遍尤其明显), 所以修前打头时 "修后对修前" 偏正, 修后打头时偏负. 两遍合起来可以消去它: 设 r1 是修前打头那遍每轮 "修后 / 修前" 的中位数, r2 是修后打头那遍每轮 "修前 / 修后" 的中位数, 修后对修前 = sqrt(r1 / r2) - 1, 排第二的位置效应 = sqrt(r1 * r2) - 1. 结果: `awaitSettled` 全部轮 -0.57% (位置效应 +0.90%), 低负载轮 -2.66% (+3.62%, 修后打头那遍只有 2 轮低负载); `awaitPending` 全部轮 -6.53% (+2.65%), 低负载轮 -3.84% (+5.61%).

结论: 修后对修前的变化落在 A/A 对照与位置效应的噪声之内, 消去位置效应后两个基准都不慢 (-0.6% 到 -6.5%, 修后略快也只是噪声, 不算改进), 低于 10% 门槛, 不需要优化. 与分析一致: 每次 await 的路径没有变, async 函数启动多出的几条指令在 1000 次 await 里摊薄. 低负载轮的绝对值 (约 280 us) 高于 Q64 优化那一遍 JMH 的 203 us, 原因是本机负载与反射调用, 只比较同一轮里的比值.

### 给宿主的注意点

- 用户可见: 解释模式 (宿主默认) 下 async 函数第一个 await 之前取栈不再抛错, 栈与编译模式一致 (少了重复的外层帧); 续体恢复后取栈的行号也对了. 宿主 changelog 6.8.1 修复一条 (宿主 6e4950fa3c, 3-Paper Q120 已按推荐先行).
- 普通函数, 生成器, 编译模式的栈不变 (`StackTraceTest` 等通过). 宿主 `PdfError` 等读 `.stack` 的模块错误不必再改.

### 证据与清理

证据目录只留文本: 定向与全量测试日志与失败清单, jar 的 sha256 / 条目差异 / slim 核对 / 宿主原 jar sha256, JVM 复现, 宿主克隆的单测与构建日志, AVD 回归与设备用例日志, 微基准原始输出 (含 `jmh/alt/` 的交替计时源码与统计脚本) 与 jmh jar 的 sha256 (`jmh-jars.sha256`). jar 与 jmh jar 都能由提交重建, 不保留. 宿主克隆, 插件导出副本, 基线克隆随会话清理删除.

## Q70 - Q72 调试回调 (2026-11-13, 子会话 probe-rhino-fix)

来源: 3-Probe 主题 P0.1 的调试回调 spike (看板笔记 `.claude/boards/notes/3-probe/debug-core-spike.md`) 发现两个上游缺陷与一个接口限制, 维护者 2026-11-13 拍板 3-Probe Q31.1 - Q31.3 都选 (a) 修 fork (Q31.3 是非推荐项: "未捕获" 异常要停在抛出点, 而不是等异常离开最外层脚本帧). 对应附录 C Q70 / Q71 / Q72. 证据目录 `build/upstream-sync/probe-rhino-fix-20261113/` (git 忽略). 只改解释器 (V1, 宿主的模式) 与 Promise / async 的 Java 边界; InterpreterV2 与编译模式不改.

### Q70 `debugger` 语句的行号

- 根因 (上游缺陷): `CodeGenerator` 处理 `Token.DEBUGGER` 时只发 `Icode_DEBUGGER`, 不更新行号. 解释器在 `onDebuggerStatement` 之前没有 `onLineChange`, 调试器看到的还是上一条语句的行.
- 改法: 先 `updateLineNumber(node)`. 钩子 1 行 (class syntax 标记, 与 Q58 - Q60 的行号修复同类).

### Q71 续体恢复的 enter / exit

- 根因 (上游缺陷): `Interpreter.processThrowable` 恢复续体时只对 `useActivation` 的帧重新 `enterFrame` (原意是重新压活动对象), 而 `exitFrame` 对每个有 `debuggerFrame` 的帧都调 `onExit`. 没有活动对象的函数帧与脚本顶层帧恢复后只有 `onExit`, 调试器的帧栈错位 (宿主的 `continuation` 协程 API 触发, 宿主现有的编辑器调试器同样受影响).
- 改法: 条件改为 `x.useActivation || x.debuggerFrame != null`. `AInterpreter.enterFrame` 本来就分别处理两者 (有活动对象时压栈并以活动对象调 `onEnter`, 只有调试帧时以 `DebugScope` 调 `onEnter`), 所以没有调试器时行为不变. 上游 InterpreterV2 的同一分支已经是这个条件 (`isFrameEnterExitRequired`), 本修复让 V1 与它一致. 钩子 3 行 (改动的上游行 1 行, 说明 2 行).

### Q72 抛出时的 `willBeCaught`

新回调 (`debug/DebugFrame.java`, 默认方法, 源码与二进制兼容):

```java
default void onExceptionThrown(Context cx, Throwable ex, boolean willBeCaught) {
    onExceptionThrown(cx, ex);
}
```

只有解释器 (V1) 调三参数版本; 调用时机与次数沿用上游 (只对 `RuntimeException`, 异常每进入一次解释循环的异常分派回调一次: finally 末尾重抛, for-of 关闭迭代器后重抛, 跨过 Java 帧回到外层解释循环都会对同一异常再报, 判断一致). 只覆写两参数版本的调试器 (Dim, 宿主现有调试器) 照常收到回调.

判断 (`CatchPrediction`, 新文件):

- 同步部分: 先按解释器的 `exState` 规则看异常能不能进 catch (`EX_CATCH_STATE`; `ContinuationPending` 与生成器关闭是引擎控制流, 报 true), 再沿 `parentFrame` 逐帧查异常表 (覆盖 `pc - 1` 的 catch 项), 到一次解释循环的底部后经 `previousInterpreterFrame` 跨过中间的 Java 帧继续查. finally 不算; 总是重抛的 catch (catch 块里有 `RETHROW`: for-of / 解构的迭代器关闭, for await 的关闭, 没有默认分支的条件 catch) 由 `CodeGenerator` 在异常表里记为类型 2, 解释时与 catch (0) 相同, 预测时不算.
- 异步边界: 把 JS 异常转成 Promise rejection 的 Java 代码在有调试器时登记一个 `Boundary` (所在的外层解释帧, 要被拒绝的 promise, 是否同步段), 栈在 `Context.catchBoundary`: Promise 执行器 (同步段), `Promise.try` (同步段), `callThenable`, 反应任务 (`Reaction.invoke`), async 函数与 async 生成器的驱动 (`AsyncFunctionDriver.run`; 调用者还没拿到 promise 的那一段由 `callerRun` / `callerReturned` 标为同步段). 走到边界时看该 promise 的拒绝反应: then / catch 的处理函数算捕获; 没有处理函数的 then 与 finally 顺着派生 promise 继续查; await 的反应 (`AsyncFunctionDriver.Rejected`) 看挂起帧在 await 处有没有 catch, 没有就顺着该 async 函数的 promise 查; 引擎看不懂的 Java 反应 (宿主 `AsyncRuntime.await` 的 lambda 等) 算捕获; 已解决或已落定的 promise 上 rejection 被忽略, 算捕获; 没有反应时, 同步段继续查调用者的帧, 否则 false. 反应链深度上限 64, 超过算捕获.
- 保守值 (派生决定见附录 C Q72): Java 代码在帧之间吞掉异常时看不到, 报 false; 同步段交给调用者的处理器, 所以 `f().catch(h)` 与 `new Promise(throwing).catch(h)` 的这一段报 false (3-Probe Q45, 已按推荐先行); `Promise.all` / `race` / `any` / `allSettled` 迭代时的错误与 thenable 的 `then` getter 抛出没有边界, 由调用者的处理器判断; finally 里 `return` / `break` 吞掉异常不预测, 报 false; 其他解释器的帧报 false; 中途接上调试器时, 之前进入的边界不在栈里.
- 没有调试器时: 预测在原有的 `frame.debuggerFrame != null` 分支里, 不查表; 每个边界只做一次 `cx.debugger == null` 判断与一个 try / finally (`CatchPrediction.enter` 返回 null), async 驱动器每次启动或恢复多两次 boolean 字段读写; 不分配. 异常表多一种类型值, 解释器的展开逻辑只区分 "是不是 finally (1)", 不受影响.

钩子 90 行 (`NativePromise` 63, `DebugFrame` 13, `CodeGenerator` 9, `Interpreter` 4, `Context` 1), fork 自有文件 `CatchPrediction` (新), `AsyncFunctionDriver`, `AsyncThreads`, `NativeAsyncGenerator` 的改动不计钩子. HOOKS 合计 1083 -> 1177 (Q70 1, Q71 3, Q72 90).

### 回归测试

`rhino/src/test/java/org/mozilla/javascript/tests/classsyntax/DebugCallbacksTest.java` 20 例 (JUnit 5, 解释模式, ES6, `generatingDebug`). 记录器检查每帧 enter / exit 成对, 并把每次 `onExceptionThrown` 记成 "<帧名> caught|uncaught".

- Q70: `debugger` 报自己的行 (修前报上一条语句的行).
- Q71: 续体捕获后恢复, 没有活动对象的函数帧与脚本顶层帧各一例 (修前 enter / exit 不成对).
- Q72: 同帧 / 外层帧的 catch, 没有 catch, 只有 finally (末尾重抛再报一次), catch 写在 try 之后, for-of 体内抛出 (合成的关闭 catch), Java 帧夹在中间 (`forEach`, 不捕获的 Java 函数, 吞掉异常的 Java 函数), 生成器 (`next`, `throw`, `return` 关闭), 续体 (`ContinuationPending` 与恢复后的抛出), then 处理函数 (catch / then 第二参数 / 无 / finally), 执行器与 `Promise.try`, async 函数 (await 之后, 被另一个 async 函数 await, 第一个 await 之前), async 生成器; 只覆写两参数方法的帧照常收到回调.
- 逐情形的值与回调次数表在 3-Probe 看板笔记 `rhino-debug-fixes.md`.

### 验证 (2026-11-13)

- 全量 (JDK 21, 五模块 `--rerun-tasks`, 含全部模块 `spotlessCheck`, 34 分 7 秒): 175140 例 27 失败 21 跳过; 对基线 Q68 (175120 / 27 / 21) 按名字对照, 27 项逐条同名, 新增失败 0; 多出的 20 例是 `DebugCallbacksTest`. 门禁 (`HooksRegistryTest` 1177 行, `TokenUniquenessTest`, `ClassChainUniquenessTest`, `MessageTranslationsTest`) 在全量中通过; 钩子标记检查, `git diff --check`, `generate_markdown.py --check` 通过.
- jar: 4a33ad867 的 `rhino-all` shadowJar (JDK 25), sha256 `cc9bdd7a...dab8c5`, 3535739 字节. 对宿主原 jar (`30cc8160`, Q68) 条目 1549 -> 1554: 新增 5 个类 (`CatchPrediction`, `CatchPrediction$Boundary`, `AsyncFunctionDriver$Rejected`, `NativePromise$CatchFinally`, `AsyncThreads$1`), 删除 0, 变化 165 个类 (都属于改动的文件, 其中 `Interpreter$Do*` 148 个是常量池变化). 完整 jar 含 tools/debugger, XML, Messages 与服务资源. 宿主 slim jar 排除 331 项 (与 Q68 相同), 新增与变化的条目都在 slim jar 里.
- 宿主: jar 单独提交 8a8faef3b9 (父提交 ad616a24e1), 宿主源码不用改. 隔离克隆 (`E:/.cache/probe-rhino-fix`, 即 8a8faef3b9) `:app:testAppDebugUnitTest` 7339 例 3 失败 27 跳过, Rhino / 调试 / async / Promise 相关 28 个类 178 例全过; 3 个失败与 jar 无关: `ScriptModuleArityTest` 与依赖它的 `PickResultTypeInitOrderTest` 是已知的 camera.* 基线, `RuntimePdfBridgeTest.newContractOptionsCrossTheBridgeLikeRhinoOptions` 是宿主 2822672962 (3-Paper Q81 (B) 放开 `displayNames`) 之后测试没跟着改的既有失败 (测试只走 JSON 选项, 不经过 Rhino). `assembleAppDebug`, `assembleInrtDebug`, `assembleAppDebugAndroidTest` 通过.
- 3-Probe 的调试回调 spike (`.claude/boards/notes/3-probe/debug-core-spike/`, JUnit 4, 18 例): 旧 jar 失败 3 例 (`defect1_debuggerStatementLine`, `defect2_continuationWithoutActivation`, `defect2_continuationWithActivation`), 新 jar 18 / 18; 其余 15 例的结论不变 (只覆写两参数 `onExceptionThrown` 的记录器照常收到回调).
- 设备: 见附录 B 第四次 jar 复跑. 修复动了 Promise 与 async 的 Java 边界, 所以除 `device_rhino_check.py` (app 与 inrt) 外, 还跑了 `device_promise_check.py --sample --scenarios` 与 `device_script_errors.py`.
- 微基准 (没有调试器时的开销): 进程内交替计时 (沿用 Q68 的 `AltBench` 与 `altstat.py`; 修前 = 宿主原 jar `30cc8160`, 修后 = 本 jar, 第三方是打头一方的第二份 (A/A 对照); 两种打头顺序各 31 轮, 解释模式), 消去位置效应后 `awaitSettled` +2.56%, `thenSettled` +1.05%, `awaitPending` -3.51%, 都在同一遍 A/A 对照的范围 (-0.91% 至 +12.23%) 以内, 低于 10% 门槛, 测不出变慢. 本机当时另有其他会话的模拟器, 各轮负载起伏大 (`awaitSettled` 全部轮的中位数 510 - 730 us/op, 低负载轮约 285), 低负载轮很少, 只作参考. 分配没有测 (进程内计时不带 gc 分析); 没有调试器时新代码不分配 (`CatchPrediction.enter` 返回 null).

| 基准 (us/op, 各方全部轮的中位数) | 打头 | 修前 | 修后 | 修后对修前 (每轮比值的中位数) | A/A 对照 |
|---|---|---:|---:|---:|---:|
| `awaitSettled` | 修前 | 509.97 | 585.26 | +3.93% | -0.91% |
| `awaitSettled` | 修后 | 678.68 | 729.94 | +1.22% | +4.02% |
| `thenSettled` | 修前 | 2314.66 | 2482.14 | +0.00% | +12.23% |
| `thenSettled` | 修后 | 2683.29 | 2637.82 | +2.11% | +1.65% |
| `awaitPending` | 修前 | 2692.12 | 2731.39 | -1.13% | -0.52% |
| `awaitPending` | 修后 | 3644.31 | 3188.52 | -5.83% | +1.97% |

消去位置效应 (`altstat.py` 合并两种打头): `awaitSettled` +2.56% (低负载轮 4 / 1 轮: -1.53%), `thenSettled` +1.05% (5 / 4 轮: +5.22%), `awaitPending` -3.51% (26 / 13 轮: -2.21%).

### 给宿主的注意点

- 宿主现有的编辑器调试器只覆写两参数版本, 行为不变; 续体恢复后它也会收到 `onEnter` (Q71), 帧栈不再错位. `debugger` 语句停在自己的行 (Q70).
- 3-Probe 的调试核心 (P1.4) 覆写三参数版本, 按异常对象去重, 忽略 `ContinuationPending` 与 `GeneratorClosedException`, "未捕获" = 第一次回调 `willBeCaught == false`; 保留最外层帧 `onExit(byThrow)` 与未处理 rejection 跟踪兜底 (3-Probe T53 - T55).
- 没有调试器时脚本行为不变 (全量与微基准见上).

### 证据与清理

证据目录 `build/upstream-sync/probe-rhino-fix-20261113/` (git 忽略): 全量 `full-tests.log`, `full-time.txt`, `full-failures.txt`, `now.names`; jar `shadowjar.log`, `jar.commit`, `jar.sha256`, `rhino-all-q72.jar`, `jar-diff.txt`, `slim-check.txt`; spike `spike-old-jar.txt`, `spike-new-jar.txt`; 宿主 `host-build.log`, `host-time.txt`, `host-unittest-summary.txt`; 设备 `device-app.log`, `device-inrt.log`, `device-promise-*.log`, `device-errors-*.log`, `emu-*.log`; 微基准 `alt/` (每轮数据与 `altstat.txt`). 宿主隔离克隆, 两台只读 AVD 实例与本会话的 Gradle 守护进程已在会话结束前清理, 设备上没有留下文件 (只读实例关闭后不落盘).

## Q69 尾调用取栈 (2026-11-13, 子会话 rhino-q69)

来源: 附录 C Q69 (paper-rhino-fix 在 Q68 时登记为附带观察), 维护者 2026-11-13 19:33 选 B (发 fork 小卡定位, 是缺陷就修), 由 3-Paper 调度 local_b7f837bb 代发. 现象: rhino-tools shell (`-opt -1`) 里 `[1].map(function b() { return [1].map(function c() { return leaf(); })[0]; })[0]`, `leaf` 取 `new Error().stack`, 栈是 `leaf, c, b`, 丢了脚本顶层; `-opt 9` 完整.

### 结论

- 上游缺陷, 与 class / async 无关: 上游 master 82e0fa065, b01caa57c (3-Probe 之前) 与 4a33ad867 都能复现, fork 没有改过这段.
- 触发条件不是 shell 的 `Global`, 也不是嵌入方式, 而是尾调用. `CodeGenerator` 只在 `!compilerEnv.isGenerateDebugInfo() && !itsInTryFlag` 时为 `return f()` 生成 `Icode.TAIL_CALL`. `CompilerEnvirons.initFromContext` 的默认值是 `!cx.isGeneratingDebugChanged() || cx.isGeneratingDebug()`, 即没动过开关时生成调试信息, 不做尾调用. shell 的 `ShellContextFactory.onContextCreated` 总是 `setGeneratingDebug(generatingDebug)` (不带 `-debug` 时为 false), 所以 shell 解释模式做尾调用.
- 宿主不受影响: 宿主从不对脚本关调试信息 (只有 `Dim.do_eval` 临时关, 之后设回 true; `UiPreview*` 的 `CompilerEnvirons` 只用来解析). 嵌入对照 (`evaluateString`, 解释模式): 默认与 `setGeneratingDebug(true)` 完整, `setGeneratingDebug(false)` 丢帧; 编译模式都完整. 所以 Q68 交接里 "宿主嵌入方式正常" 成立, 原因是调试信息, 不是嵌入方式. 任何关掉调试信息的解释模式嵌入方都会遇到.

### 根因

- 解释器的帧分组: 同一次 `interpretLoop` 里的帧经 `parentFrame` 相连; 一组的第一帧 (由 Java 调起, `parentFrame == null`) 的 `previousInterpreterFrame` 指向调起这次 Java 调用的解释器帧. `RhinoException.getScriptStack` 每遇到一个 `Interpreter.interpretLoop` 的 Java 帧消费一组 (`AInterpreter.getScriptStackElements` 沿 `parentFrame`, 组尾再走 `previousInterpreterFrame`), 组比 Java 帧多时多出的 (最外层) 组被丢掉.
- `DoCallByteCode` 的 `TAIL_CALL`: 释放当前帧, 新帧以 `frame.parentFrame` 为父帧. 当前帧是一组的第一帧时父帧为 null, `initFrame` 取 `cx.lastInterpreterFrame` 当新帧的 `previousInterpreterFrame`, 而这时它就是正被释放的帧本身. 于是新帧后面挂着一个已释放的 "幻影组" (被替换的帧和它原来的前一组), 组数比 `interpretLoop` 的 Java 帧多一个, 最外层的组 (例子里的脚本顶层) 被丢掉, 幻影帧 `c` 反而出现在栈里. 每多一层这样的尾调用就多丢一组.
- 同一路径的另一个上游缺陷: 新帧不继承被替换帧的 `isContinuationsTopFrame`. `callFunctionWithContinuations(top)` 里 `top` 以 `return inner()` 结尾时, `inner` 里 `cx.captureContinuation()` 报 `IllegalStateException` ("Cannot capture continuation from JavaScript code not called directly by executeScriptWithContinuations or callFunctionWithContinuations"); 带调试信息时正常. 上游同样如此 (检查在冻结之前是 Q67 的改动, 与本缺陷无关).

### 改法

`Interpreter.DoCallByteCode` 的 `TAIL_CALL` 分支, 只在被替换的帧没有父帧时:

- `initFrame` 之前把 `cx.lastInterpreterFrame` 设为被替换帧的 `previousInterpreterFrame`, 新帧接到被替换帧原来的位置 (`parentPC` 也由它算). 不必还原: 随后 `interpretFunction` 会把它设为新帧; `initFrame` 里的 `enterFrame` (调试器的 `onEnter`) 看到的也是调起这次 Java 调用的帧, 与普通调用时看到调用者一致.
- `initFrame` 之后新帧继承 `isContinuationsTopFrame`.
- 钩子 10 行 (说明 2 行, 两处各 4 行, 其中改动的上游行 1 行), 标记 `async` (与 Q67 / Q68 同类的取栈与续体修复), HOOKS 1177 -> 1187 (async 440 -> 450).

尾调用本身不变: 解释模式不生成调试信息时 `return f()` 的调用者帧仍不进栈 (上游行为, 修后例子里的栈是 `leaf, b, 脚本顶层`, 编译模式是 `leaf, c, b, 脚本顶层`).

### 回归测试

`rhino/src/test/java/org/mozilla/javascript/tests/classsyntax/TailCallStackTest.java` 5 例, 每例都关调试信息 (`setGeneratingDebug(false)`). 以尾调用结尾的函数命名为 `tail*`: 期望值是编译模式的栈, 带调试信息的解释模式与它相同, 不生成调试信息的解释模式是去掉 `tail*` 帧之后的同一串, 三种运行同一个期望.

- 一层: 问题里的例子 (修前 `leaf:2 tailInner:3 outer:3`, 应为 `leaf:2 outer:3 -:3`).
- 每层都在组首尾调用, 含组首连续两次尾调用 (修前 `leaf:2 tailD:5 tailC:4 inner:4`, 丢了 `outer` 与脚本).
- 组内的尾调用 (父帧不为 null, 上游本来就对) 与组首的尾调用并存.
- 抛错时 Java 侧 `EcmaError.getScriptStack()` (修前 `thrower:3 tailT:4 tailInner:5`).
- 续体 (只有解释模式): `callFunctionWithContinuations` 的顶层函数尾调用后捕获并恢复, 恢复后取栈 (修前 `IllegalStateException`).
- 修前 5 例全部失败, 失败的都是不生成调试信息的那一项; 修后 5 例通过.

### 进度

- 修复提交 7376b195b: `Interpreter` 钩子, `TailCallStackTest`, HOOKS (1187 行), fork changelog 2026-11-13 修复一条 (10 语言, 生成的 CHANGELOG / README 同步). 文档提交: 本节, ROADMAP 附录 A "基线 Q69", 附录 C Q69 结果与 Q73.
- 修后复现: shell `-opt -1` 的栈是 `leaf, b, 脚本顶层` (`c` 是尾调用者, 不进栈), `-opt 9` 与 `-debug` 不变; 嵌入对照的 `setGeneratingDebug(false)` 解释模式同样带上脚本顶层; 续体对照两种设置都 `resumed 42`.
- 全量 (JDK 21, 五模块 `--rerun-tasks`, 含全部模块 `spotlessCheck`, 46 分 35 秒): 175138 例 27 失败 21 跳过; 对基线 Q70 - Q72 (175140 / 27 / 21) 按名字对照, 27 项逐条同名, 新增失败 0. 例数: 隔离克隆只有五个模块的结果, 基线的 175140 含主工作区 10-30 遗留的 `rhino-kotlin` 5 例与 `testutils` 2 例 (`junit_failures.py` 读结果根下全部模块), 同口径为 175145; 逐类对照只多 `TailCallStackTest` 5 例 (`class-counts-diff.txt`). 门禁 (`HooksRegistryTest` 1187 行, `TokenUniquenessTest`, `ClassChainUniquenessTest`, `MessageTranslationsTest`) 在全量中通过; `git diff --check`, `generate_markdown.py --check` 通过.
- 宿主: 不受影响 (见结论), 宿主 jar (8a8faef3b9, fork 4a33ad867) 本卡不换, 登记 Q73 (A 随下一次 fork 改动换 jar 时带上, 推荐, 已先行). 没有用设备.

### 证据与清理

证据目录 `build/upstream-sync/rhino-q69-20261113/` (git 忽略): 复现 `repro/` (源码 `q69a.js`, `q69b.js`, `nest.js`, `Embed.java`, `Cont.java`; 修前 `pre-fix-up.txt` (上游 82e0fa065), `pre-fix-b01.txt`, `pre-fix-4a33.txt`, 三份相同; 修后 `post-fix.txt`), 定向 `targeted.log`, 全量 `full-tests.log`, `full-time.txt`, `full-failures.txt`, `now.names`, 逐类例数 `class-counts.txt` 与 `class-counts-diff.txt` (`counts.py`), 修后 jar 构建与复现的脚本 `postfix_and_full.sh`. 隔离克隆, 临时 jar 与本会话的 Gradle 守护进程已在会话结束前清理.

## 3-Probe P10.2a 数据断点写入钩子 (2026-11-17, 子会话 probe-dbp-core)

### 结论

3-Probe 的数据断点 (附录 C Q74, 3-Probe Q34 = A) 只监视写入, 钩子按 3-Probe P10.1 评估推荐的写法 C2 (3-Probe T226) 实现; 没有监视时属性写入只多一次位测试 (与原有的 `READONLY` 判断合成), 寄存器写入多一次空值判断. G8441 上未启用时与原 jar 同进程比都在 1.05 内 (数字见附录 A "基线 P10.2a").

### 改法

- 新文件 `DataWatches` (公开 API, 在 `org.mozilla.javascript` 包内以便访问槽): `checkProperty` / `watchProperty` 监视对象的自有数据属性与数组元素 (键为名称, 符号或 `Integer` 下标), `checkVariable` / `watchVariable` 监视作用域里的变量 (调试器 `onEnter` 收到的寄存器视图, `NativeCall`, `LocalScope`, `TopLevel` 先自己的槽再 `globalThis`); `Watch` (`getKey`, `getOwner`, `isRegister`, `isValid`, `cancel`); `Listener.onWrite(cx, watch, newValue)` 在写入的线程上调用, 值已写入 (`Object.defineProperty` 在写入之前, 只在值改变时), 可能在槽表的锁或内建函数之内, 无 Context 的线程上 `cx` 为 null, 监听器抛出的异常被忽略; 不能监视的原因 `Unwatchable` = NOT_FOUND / ACCESSOR / BUILT_IN / READ_ONLY / NOT_SUPPORTED.
- 钩子 72 行 (HOOKS.md 第 3 节): `StandardSlot` 的隐藏位 `WATCHED` 0x4000 (`getAttributes` 去掉, `setAttributes` 保留, 反序列化清除), `setValue` 把它与 `READONLY` 合成一次位测试, 命中后转到单独的方法 `special` (只读判断与监视都在里面), 原方法体改名 `setPlain`; 复制构造函数复制监视 (`copyScope`, 槽表扩容); `ScriptableObject.setSlotValue` 补一处 (`defineProperty` 带 value 的旁路); `NativeArray.leaveDenseForWatch` (监视元素时转出密集存储, 不转回); `ACallFrame.dataWatches` 与 `SETVAR` / `SETVAR1` / `VAR_INC_DEC` 写后各一次空值判断; `AInterpreter.DebugScope` 的帧与寄存器下标访问.
- 监视表: 槽用 `WeakHashMap<Slot, SlotWatch[]>`, 监视持对象的弱引用 (删除, 改成访问器, 回收后 `isValid` 为 false); 寄存器挂在帧上的链表里, 帧退出时由调试器取消 (帧被回收前一直有效).
- 与 spike 的差异: `defineProperty` 只在值改变时报 (`Object.freeze` 以原值重定义每个属性, spike 的写法会误报一次); 同一位置可挂多个监视; 监听器异常被吞掉.

### 回归测试

`rhino/src/test/java/org/mozilla/javascript/tests/classsyntax/DataWatchesTest.java` 12 例, 解释与编译两种模式 (寄存器只在解释模式): 属性写入 (=, 复合赋值, 自增, `Object.assign`, 解构), `defineProperty` (同值与只改特性不报), 隐藏位不外露与冻结后不再写入, 原型遮蔽不算原型属性的写入, 删除与替换后失效, 数组元素 (`fill` / `reverse` / `sort`, `length` 为 BUILT_IN, 空位 NOT_FOUND, 缩短 `length` 后失效), 全局变量 / 顶层与块级 `let` (每次迭代复制作用域时跟随) / `const` 为 READ_ONLY, 闭包变量 (外层返回后仍有效), 寄存器局部变量, 寄存器常量与取消, 不支持的位置, 符号键 / 多个监听器 / 无 Context 线程的写入.

### 进度

- 代码提交 687816a46: `DataWatches`, 钩子 72 行, `HooksRegistryTest` 认新标记, `DataWatchesTest`, HOOKS.md (1187 -> 1259 行), fork changelog 2026-11-17 新功能一条 (10 语言, 生成的 CHANGELOG / README 同步). 文档提交: 本节, ROADMAP 附录 A "基线 P10.2a", 附录 C Q74 与 Q73 结果.
- 全量与开销见附录 A "基线 P10.2a". 测量方法: spike 的 `DalvikBench` 驱动 (同一 `app_process` 里两个 `PathClassLoader`) 单进程跑一次时同一 jar 的两份之间也能差 4% - 14% (装载顺序与 JIT 状态), 所以改为 8 个独立进程, 每个进程交替运行两份 jar 并轮换先后, 取各进程中位数比值的中位数, 另做 A / A 空白对照.
- 宿主: jar 随 3-Probe P10.2b (宿主调试核心) 一起换入, 那时跑宿主单测, debug / inrt 构建与设备用例.

### 证据与清理

`build/upstream-sync/probe-dbp-core-20261117/` (git 忽略): `full-tests.log`, `full-time.txt`, `full-failures.txt`, `now.names` / `base.names` / `names.diff` (空), `bench/` (A / B jar, 改写后的 spike harness, `multi.py`, 三次设备测量的原始输出 `art-run1.txt` / `art-multi-AB.txt` / `art-multi-AA.txt` 与汇总). 隔离克隆与设备上的 `/data/local/tmp/probe-dbp-core` 在会话结束时清理.
