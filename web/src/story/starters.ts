// Starting points for a first request: the easy prompt of each genre in the eval set (eval/prompts.json, level 1),
// and a template per genre with blanks to fill in. Built in, no request to the backend.

export const BLANK = '＿＿＿';

export interface Starter { genre: string; label: string; example: string; template: string }

export const STARTERS: Starter[] = [
  {
    genre: '躲避', label: '躲陨石',
    example: '一个躲陨石小游戏：左右方向键移动飞船，陨石从上往下落，碰到就结束，显示存活秒数，空格重新开始',
    template: `一个躲避小游戏：方向键控制${BLANK}移动，${BLANK}从上往下落，碰到就结束，显示存活秒数，空格重新开始`,
  },
  {
    genre: '接物', label: '接金币',
    example: '一个接金币游戏：方向键左右移动篮子，金币从天上掉下来，接到加分，漏掉 5 个就结束',
    template: `一个接物小游戏：方向键左右移动${BLANK}，${BLANK}从天上掉下来，接到加分，漏掉 ${BLANK} 个就结束，空格重新开始`,
  },
  {
    genre: '贪吃蛇', label: '贪吃蛇',
    example: '一个经典贪吃蛇：方向键控制，吃到食物变长加分，撞墙或撞到自己结束，空格重新开始',
    template: `一个贪吃蛇小游戏：方向键控制，吃到${BLANK}变长加分，${BLANK}就结束，显示得分，空格重新开始`,
  },
  {
    genre: '打砖块', label: '打砖块',
    example: '一个打砖块游戏：方向键移动挡板，小球反弹打碎上方的砖块，球掉下去就结束，砖块全碎就胜利',
    template: `一个打砖块小游戏：${BLANK}控制挡板，小球反弹打碎砖块得分，砖块碎掉时${BLANK}，球掉下去就结束，空格重新开始`,
  },
  {
    genre: '跳跃', label: '小恐龙跑酷',
    example: '一个小恐龙跑酷：空格跳跃躲开仙人掌，速度越来越快，显示距离分数',
    template: `一个跳跃小游戏：空格让${BLANK}跳起来，躲开${BLANK}，速度越来越快，碰到就结束，显示分数，空格重新开始`,
  },
  {
    genre: '射击', label: '打飞机',
    example: '一个打飞机游戏：方向键移动战机，空格发射子弹，击落敌机得分，被撞到就结束',
    template: `一个射击小游戏：方向键移动${BLANK}，空格发射${BLANK}，击中${BLANK}得分，被撞到就结束，空格重新开始`,
  },
  {
    genre: '益智', label: '记忆翻牌',
    example: '一个记忆翻牌游戏：4x4 的卡片，翻开两张相同的就消除，全部消除显示用了多少步',
    template: `一个益智小游戏：${BLANK}，${BLANK}就过关，显示用了多少步，按 R 重新开始`,
  },
  {
    genre: '点击反应', label: '打地鼠',
    example: '一个打地鼠：九宫格里随机冒出地鼠，点击得分，30 秒倒计时，结束显示总分',
    template: `一个点击反应小游戏：屏幕上随机出现${BLANK}，点击得分，${BLANK} 秒倒计时，结束显示总分，空格重新开始`,
  },
];
