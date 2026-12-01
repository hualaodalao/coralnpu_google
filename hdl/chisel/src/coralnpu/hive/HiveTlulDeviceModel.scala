// Copyright 2026 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package coralnpu.hive

import bus.TLULHost2Device
import chisel3._
import chisel3.simulator.PeekPokeAPI
import scala.collection.mutable
import scala.util.Random

/** Byte-granular model of the device behind one Hive TL-UL host port. `drive` puts a response
  * on the D channel, `capture` takes the request on A and the response the host has accepted.
  * Both must see the handshakes of one cycle as the design samples them, so a testbench calls
  * `drive` first, pokes its own ready signals, then `capture`, then steps the clock.
  *
  * @param errorAt
  *   answers a bus error for accesses that touch the address
  * @param range
  *   the only addresses the port may carry; anything else is a violation
  */
class HiveTlulDeviceModel(
  val busBytes: Int,
  val errorAt: Long => Boolean,
  rnd: Random = new Random(1),
  range: Option[(Long, Long)] = None
) extends PeekPokeAPI {
  private val beats = mutable.Map[Long, BigInt]()
  private val due   = mutable.ArrayBuffer[(Int, Int, BigInt, Boolean)]()
  // A response the host has not taken yet; it stays on the D channel until then.
  private var held = Option.empty[(Int, Int, BigInt, Boolean)]
  var cycle      = 0
  var aCount     = 0
  var stalled    = false
  var lastFirst  = false
  val kinds      = mutable.Set.empty[Int]
  val violations = mutable.ArrayBuffer[String]()

  private val wordMask = BigInt(0xffffffffL)

  private def beatAddr(addr: Long) = addr & ~((busBytes - 1).toLong)
  private def lane(addr: Long)     = (addr & (busBytes - 1)).toInt

  private def get(addr: Long): BigInt = beats.getOrElse(beatAddr(addr), BigInt(0))
  private def set(addr: Long, value: BigInt): Unit = beats(beatAddr(addr)) = value

  private def setByte(addr: Long, value: Int): Unit = {
    val shift = 8 * lane(addr)
    set(addr, (get(addr) & ~(BigInt(0xff) << shift)) | (BigInt(value) << shift))
  }
  private def byteAt(addr: Long): Int = ((get(addr) >> (8 * lane(addr))) & 0xff).toInt

  def store(addr: Long, bytes: Int): Unit =
    (0 until bytes).foreach(i => setByte(addr + i, ((addr + i) * 0x9e3779b9L >>> 0).toInt & 0xff))
  def block(addr: Long, bytes: Int): BigInt =
    (0 until bytes).foldLeft(BigInt(0))((acc, i) => acc | (BigInt(byteAt(addr + i)) << (8 * i)))
  def memory: Map[Long, Int] =
    beats.keys.flatMap(a => (0 until busBytes).map(k => (a + k) -> byteAt(a + k))).toMap
  def answered: Boolean = due.isEmpty && held.isEmpty

  def capture(tl: TLULHost2Device[_, _]): Unit = {
    val d = tl.d
    if (held.nonEmpty && d.valid.peek().litToBoolean && d.ready.peek().litToBoolean) held = None
    val a = tl.a
    if (!(a.valid.peek().litToBoolean && a.ready.peek().litToBoolean)) return
    val addr   = a.bits.address.peek().litValue.toLong
    val opcode = a.bits.opcode.peek().litValue.toInt
    val param  = a.bits.param.peek().litValue.toInt
    val size   = a.bits.size.peek().litValue.toInt
    val mask   = a.bits.mask.peek().litValue
    val data   = a.bits.data.peek().litValue
    val lanes  = ((BigInt(1) << (1 << size)) - 1) << lane(addr)
    if (opcode != 1 && opcode != 2 && opcode != 3 && opcode != 4) violations += s"opcode $opcode at $addr"
    if (addr % (1L << size) != 0) violations += s"address $addr not aligned to size $size"
    if ((mask & ~lanes) != 0) violations += s"mask $mask outside size $size at $addr"
    if (opcode == 4 && mask != lanes) violations += s"Get mask $mask at $addr"
    range.foreach { case (lo, hi) =>
      val end = beatAddr(addr) + busBytes
      if (addr < lo || end > hi)
        violations += f"access [$addr%x, $end%x) outside the port range [${lo}%x, ${hi}%x)"
    }
    kinds += opcode
    val source = a.bits.source.peek().litValue.toInt
    if (opcode == 4) {
      due += ((cycle + delay, source, get(addr), errorAt(addr)))
    } else if (opcode == 2 || opcode == 3) {
      // TileLink Arithmetic and Logical on a 4-byte word, which this repo's TL-UL does not name.
      val shift  = 8 * lane(addr)
      val before = (get(addr) >> shift) & wordMask
      val arg    = (data >> shift) & wordMask
      val after  = opcode match {
        case 2 => before + arg
        case _ =>
          param match {
            case 1 => before | arg
            case 2 => before & arg
            case _ => violations += s"unsupported logical param $param at $addr"; before
          }
      }
      set(addr, (get(addr) & ~(wordMask << shift)) | ((after & wordMask) << shift))
      due += ((cycle + delay, source, before << shift, errorAt(addr)))
    } else {
      // A partial put names beat lanes, not bytes counted from the address.
      for (i <- 0 until busBytes if mask.testBit(i)) setByte(beatAddr(addr) + i, ((data >> (8 * i)) & 0xff).toInt)
      due += ((cycle + delay, source, BigInt(0), errorAt(addr)))
    }
    aCount += 1
  }

  // A request leaves on the edge that ends its cycle; 2 leaves one idle cycle before the answer.
  private def delay = if (stalled) 1 << 20 else 2 + rnd.nextInt(4)

  def releaseAll(): Unit = due.indices.foreach(i => due(i) = due(i).copy(_1 = cycle))

  def drive(tl: TLULHost2Device[_, _]): Unit = {
    val d = tl.d
    val eligible = due.indices.filter(due(_)._1 <= cycle)
    if (held.isEmpty && eligible.nonEmpty) held = Some(due.remove(eligible(if (lastFirst) eligible.length - 1 else 0)))
    d.valid.poke(held.nonEmpty.B)
    held.foreach { case (_, source, data, error) =>
      d.bits.source.poke(source.U)
      d.bits.data.poke(data.U)
      d.bits.error.poke(error.B)
    }
  }
}
